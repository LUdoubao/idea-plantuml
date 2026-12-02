package com.github.ideaplantuml;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** 后台进程客户端；在独立 JVM 内渲染，IDE 仅接收并校验有界图形帧。 */
final class RendererClient {
    /** 输入以 UTF-8 字节计量，超过即拒绝，避免在子进程之外放大内存。 */
    static final int MAX_INPUT_BYTES = 256 * 1024;
    /** 规范化前的原始 SVG 帧上限，与 IDE 侧安全规范化限额一致。 */
    static final int MAX_SVG_BYTES = 2 * 1024 * 1024;
    /** PNG 帧上限；导出失败时只允许固定的短诊断文本。 */
    static final int MAX_PNG_BYTES = 8 * 1024 * 1024;
    static final int MAX_ERROR_BYTES = 4096;
    static final int MAX_SIDE = 4096;
    static final long MAX_PIXELS = 8_000_000;
    /** 协议魔数固定为 ASCII "PUML"，双端不再支持 v1 帧。 */
    private static final int MAGIC = 0x50554D4C;
    private static final short VERSION = 2;
    private static final byte PURPOSE_PREVIEW = 0;
    private static final byte PURPOSE_EXPORT = 1;
    /** 固定分发名；ZIP 内不再出现带版本号的渲染器 JAR。 */
    private static final String RENDERER_JAR = "renderer/renderer.jar";
    private static final String ENGINE_JAR = "renderer/plantuml-asl.jar";
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    /** 请求身份由进程内单调序列生成，只用于校验响应属于本次请求。 */
    private static final AtomicLong REQUEST_IDS = new AtomicLong();

    /** 渲染输出格式；编码值与协议字段一致。 */
    enum Format {
        SVG(1), PNG(2);

        private final byte code;

        Format(int code) {
            this.code = (byte) code;
        }
    }

    /** 一次成功渲染的有界结果；payload 为该格式的原始字节，未做任何屏幕合成。 */
    record Result(byte[] payload, int width, int height) {
    }

    /** 取消可早于进程启动；绑定时复核以关闭启动与标签释放之间的竞争窗口。 */
    static final class Cancellation {
        private volatile boolean cancelled;
        private volatile boolean timedOut;
        private Process process;

        synchronized void attach(Process value) {
            process = value;
            if (cancelled || timedOut) {
                value.destroyForcibly();
            }
        }

        synchronized void cancel() {
            cancelled = true;
            if (process != null) {
                process.destroyForcibly();
            }
        }

        synchronized void timeout() {
            timedOut = true;
            if (process != null) {
                process.destroyForcibly();
            }
        }

        boolean isCancelled() {
            return cancelled;
        }
    }

    /** 所有对外异常均使用固定文案，不携带上游可能回显的源文本。 */
    static final class RenderException extends Exception {
        RenderException(String message) {
            super(message);
        }
    }

    /**
     * 启动一次独立渲染进程并返回结果。
     *
     * @param source  未保存的 PlantUML 全文快照
     * @param export  true 表示导出用途，false 表示实时预览
     * @param format  预览只允许 SVG；导出允许 SVG 或 PNG
     * @param pngScale PNG 导出倍率，1 至 3；非 PNG 时必须为 1
     * @param token   取消令牌，取消会立即强制结束子进程
     */
    Result render(String source, boolean export, Format format, int pngScale, Cancellation token)
            throws RenderException {
        // 预览只支持矢量源，PNG 仅用于用户主动导出，防止误用低分辨率位图预览。
        if (!export && format != Format.SVG) {
            throw new RenderException("预览只支持 SVG 输出");
        }
        if (pngScale < 1 || pngScale > 3 || format != Format.PNG && pngScale != 1) {
            throw new RenderException("渲染倍率参数无效");
        }
        byte[] input = source.getBytes(StandardCharsets.UTF_8);
        if (input.length < 1 || input.length > MAX_INPUT_BYTES) {
            throw new RenderException("文档为空或超过 256 KiB 输入上限");
        }
        long requestId = REQUEST_IDS.incrementAndGet();
        Process process = null;
        ScheduledFuture<?> watchdog = null;
        try {
            if (token.isCancelled()) {
                throw new RenderException("预览已取消");
            }
            Path plugin = PluginManagerCore.getPlugin(PluginId.getId("com.github.ideaplantuml.livepreview")).getPluginPath();
            Path renderer = plugin.resolve(RENDERER_JAR);
            Path engine = plugin.resolve(ENGINE_JAR);
            if (!Files.isRegularFile(renderer) || !Files.isRegularFile(engine)) {
                throw new RenderException("插件渲染组件缺失，请重新安装插件");
            }
            String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
            ProcessBuilder builder = new ProcessBuilder(java, "-Xmx256m", "-Djava.awt.headless=true",
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                    "-DPLANTUML_SECURITY_PROFILE=SANDBOX", "-DPLANTUML_LIMIT_SIZE=4096",
                    "-cp", renderer + File.pathSeparator + engine,
                    "com.github.ideaplantuml.renderer.RendererMain");
            Map<String, String> environment = builder.environment();
            // 不允许继承 JVM 注入参数，否则可能改变入口、堆限额或污染协议 stdout。
            environment.remove("JAVA_TOOL_OPTIONS");
            environment.remove("_JAVA_OPTIONS");
            environment.remove("JDK_JAVA_OPTIONS");
            environment.put("PLANTUML_SECURITY_PROFILE", "SANDBOX");
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
            token.attach(process);
            // 看门狗只在子进程实际启动后开始计时，构建器和路径检查不计入渲染超时。
            watchdog = AppExecutorUtil.getAppScheduledExecutorService()
                    .schedule(token::timeout, 10, TimeUnit.SECONDS);
            try (DataOutputStream output = new DataOutputStream(process.getOutputStream())) {
                // 帧顺序与渲染端逐字段对应；任何新增字段都必须双端同步升级版本。
                output.writeInt(MAGIC);
                output.writeShort(VERSION);
                output.writeLong(requestId);
                output.writeByte(export ? PURPOSE_EXPORT : PURPOSE_PREVIEW);
                output.writeByte(format.code);
                output.writeShort(0);
                output.writeByte(pngScale);
                output.writeInt(input.length);
                output.write(input);
            }
            Result result;
            try (DataInputStream response = new DataInputStream(process.getInputStream())) {
                if (response.readInt() != MAGIC || response.readShort() != VERSION
                        || response.readLong() != requestId) {
                    throw new RenderException("渲染器返回了不匹配的数据帧");
                }
                int status = response.readUnsignedByte();
                int responseFormat = response.readUnsignedByte();
                int page = response.readUnsignedShort();
                int responseScale = response.readUnsignedByte();
                int width = response.readInt();
                int height = response.readInt();
                int errorLine = response.readInt();
                int length = response.readInt();
                if (status < 0 || status > 6 || page != 0 || responseFormat < 1 || responseFormat > 2) {
                    throw new RenderException("渲染器返回了无效数据帧");
                }
                if (length < 1 || length > (status == 0 ? sizeLimit(format) : MAX_ERROR_BYTES)) {
                    throw new RenderException("渲染器返回了无效数据帧");
                }
                byte[] payload = response.readNBytes(length);
                if (payload.length != length || response.read() != -1) {
                    throw new RenderException("渲染器返回了不完整数据帧");
                }
                if (process.waitFor() != 0) {
                    throw new RenderException("渲染进程异常退出");
                }
                if (status != 0) {
                    // 只校验外层错误文本的 UTF-8 完整性，界面统一使用本地固定文案。
                    StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(payload));
                    throw new RenderException(statusMessage(status, format));
                }
                if (responseFormat != format.code || responseScale != pngScale) {
                    throw new RenderException("渲染器返回了不匹配的数据帧");
                }
                if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE
                        || (long) width * height > MAX_PIXELS) {
                    throw new RenderException(sizeMessage(format));
                }
                if (format == Format.PNG && !isPngHeader(payload, width, height)) {
                    throw new RenderException("渲染器返回了无效 PNG");
                }
                result = new Result(payload, width, height);
            }
            if (token.isCancelled() || token.timedOut) {
                throw new RenderException(token.timedOut ? "渲染超过 10 秒，请简化图形后重试" : "预览已取消");
            }
            return result;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new RenderException("预览已取消");
        } catch (IOException exception) {
            throw new RenderException(token.timedOut ? "渲染超过 10 秒，请简化图形后重试" : "无法读取渲染结果");
        } finally {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            if (process != null) {
                // 等待退出只发生在后台；完成前不放行项目中的下一次进程启动。
                process.destroyForcibly();
                try {
                    process.waitFor();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** 成功帧载荷上限由格式决定；SVG 与 PNG 的 2 MiB / 8 MiB 边界必须双端一致。 */
    private static int sizeLimit(Format format) {
        return format == Format.SVG ? MAX_SVG_BYTES : MAX_PNG_BYTES;
    }

    /** 只读 PNG 头部的 IHDR，不创建图像缓存；尺寸必须与协议声明一致。 */
    private static boolean isPngHeader(byte[] bytes, int width, int height) {
        if (bytes.length < 24) {
            return false;
        }
        for (int index = 0; index < PNG_SIGNATURE.length; index++) {
            if (bytes[index] != PNG_SIGNATURE[index]) {
                return false;
            }
        }
        ByteBuffer header = ByteBuffer.wrap(bytes);
        return header.getInt(16) == width && header.getInt(20) == height;
    }

    /** 失败码映射为固定中文提示，不回显子进程诊断原文。 */
    private static String statusMessage(int status, Format format) {
        return switch (status) {
            case 1 -> "PlantUML 语法错误，请检查图块和语法";
            case 2 -> "仅支持单个自包含的时序图或类图";
            case 3 -> format == Format.PNG
                    ? "导出尺寸超过 4096 单边或 800 万像素，请选择较低倍率"
                    : "图形超过尺寸或输出大小上限";
            case 4 -> "安全配置未生效，已停止渲染";
            case 5 -> "渲染失败，请检查自包含图内容";
            default -> "渲染器协议错误，请重新安装插件";
        };
    }

    /** 尺寸超限使用格式相关文案，明确建议而不静默降档。 */
    private static String sizeMessage(Format format) {
        return format == Format.PNG
                ? "导出尺寸超过 4096 单边或 800 万像素，请选择较低倍率"
                : "图形超过 4096 单边或 800 万像素上限";
    }
}
