package com.github.ideaplantuml;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.util.concurrency.AppExecutorUtil;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** 后台进程客户端；在独立 JVM 内渲染，IDE 仅接收并校验有界 PNG 帧。 */
final class RendererClient {
    /** 输入以 UTF-8 字节计量；像素上限在分配解码缓冲区之前校验。 */
    static final int MAX_INPUT_BYTES = 256 * 1024;
    private static final int MAX_PNG_BYTES = 8 * 1024 * 1024;
    private static final int MAX_ERROR_BYTES = 4096;
    private static final int MAX_SIDE = 4096;
    private static final long MAX_PIXELS = 8_000_000;
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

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

        boolean isCancelled() { return cancelled; }
    }

    /** 所有对外异常均使用固定文案，不携带上游可能回显的源文本。 */
    static final class RenderException extends Exception {
        RenderException(String message) { super(message); }
    }

    /** 每请求启动一个固定入口 JVM；看门狗覆盖写入、读取、退出与解码的完整耗时。 */
    BufferedImage render(String source, Cancellation token) throws RenderException {
        byte[] input = source.getBytes(StandardCharsets.UTF_8);
        if (input.length > MAX_INPUT_BYTES) {
            throw new RenderException("输入超过 256 KiB 上限");
        }
        ScheduledFuture<?> watchdog = AppExecutorUtil.getAppScheduledExecutorService()
                .schedule(token::timeout, 10, TimeUnit.SECONDS);
        Process process = null;
        try {
            if (token.isCancelled()) {
                throw new RenderException("预览已取消");
            }
            Path plugin = PluginManagerCore.getPlugin(PluginId.getId("com.github.ideaplantuml.livepreview")).getPluginPath();
            Path renderer = plugin.resolve("renderer/idea-plantuml-renderer-0.1.0.jar");
            Path engine = plugin.resolve("renderer/plantuml-asl.jar");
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
            try (DataOutputStream output = new DataOutputStream(process.getOutputStream())) {
                output.writeInt(input.length);
                output.write(input);
            }
            BufferedImage result;
            try (DataInputStream response = new DataInputStream(process.getInputStream())) {
                int status = response.readUnsignedByte();
                int length = response.readInt();
                if (status > 5 || length < 1 || length > (status == 0 ? MAX_PNG_BYTES : MAX_ERROR_BYTES)) {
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
                    // 校验 UTF-8 完整性，只向界面发布本地定义的状态文案。
                    StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(payload));
                    throw new RenderException(switch (status) {
                        case 1 -> "PlantUML 语法错误，请检查图块和语法";
                        case 2 -> "仅支持单个自包含的时序图或类图";
                        case 3 -> "图像超过尺寸或输出大小上限";
                        case 4 -> "安全配置未生效，已停止渲染";
                        default -> "渲染失败，请检查自包含图内容";
                    });
                }
                result = decode(payload);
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
            watchdog.cancel(false);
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

    /** 显式使用内存图像流，先读取 PNG 元信息，禁止 ImageIO 创建磁盘缓存。 */
    private BufferedImage decode(byte[] bytes) throws IOException, RenderException {
        if (bytes.length < 24 || !Arrays.equals(PNG_SIGNATURE, Arrays.copyOf(bytes, PNG_SIGNATURE.length))) {
            throw new RenderException("渲染器返回了无效 PNG");
        }
        ImageReader reader = ImageIO.getImageReadersByFormatName("PNG").next();
        try (MemoryCacheImageInputStream stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(stream, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE || (long) width * height > MAX_PIXELS) {
                throw new RenderException("图像超过 4096 单边或 800 万像素上限");
            }
            return reader.read(0);
        } finally {
            reader.dispose();
        }
    }
}
