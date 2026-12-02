package com.github.ideaplantuml.renderer;

import net.sourceforge.plantuml.FileFormat;
import net.sourceforge.plantuml.FileFormatOption;
import net.sourceforge.plantuml.SourceStringReader;
import net.sourceforge.plantuml.Scale;
import net.sourceforge.plantuml.TitledDiagram;
import net.sourceforge.plantuml.classdiagram.ClassDiagram;
import net.sourceforge.plantuml.core.Diagram;
import net.sourceforge.plantuml.core.ImageData;
import net.sourceforge.plantuml.error.PSystemError;
import net.sourceforge.plantuml.security.SecurityProfile;
import net.sourceforge.plantuml.security.SecurityUtils;
import net.sourceforge.plantuml.sequencediagram.SequenceDiagram;

import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** 单请求无界面进程；在任何 PlantUML 解析之前核验沙箱，stdout 只写协议帧。 */
public final class RendererMain {
    /** IPC 限额与客户端保持一致，防止上游生成过程无限扩张内存输出。 */
    private static final int MAX_INPUT = 256 * 1024;
    private static final int MAX_PNG = 8 * 1024 * 1024;
    private static final int MAX_SIDE = 4096;
    private static final long MAX_PIXELS = 8_000_000;
    private static final Pattern START = Pattern.compile("(?im)^\\s*@startuml(?:[ \\t]+[^\\r\\n]*)?[ \\t]*$");
    private static final Pattern END = Pattern.compile("(?im)^\\s*@enduml[ \\t]*$");

    private RendererMain() { }

    /** 消费一个长度帧并退出；诊断流不包含用户源文档或上游异常消息。 */
    public static void main(String[] args) {
        DataOutputStream protocol = new DataOutputStream(System.out);
        // 隔离上游库可能产生的控制台输出，防止其插入二进制帧。
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(new PrintStream(OutputStream.nullOutputStream()));
        ImageIO.setUseCache(false);
        try {
            if (SecurityUtils.getSecurityProfile() != SecurityProfile.SANDBOX) {
                failure(protocol, 4, "Sandbox required");
                return;
            }
            DataInputStream input = new DataInputStream(System.in);
            int length = input.readInt();
            if (length < 1 || length > MAX_INPUT) {
                failure(protocol, 2, "Input limit exceeded");
                return;
            }
            byte[] bytes = input.readNBytes(length);
            if (bytes.length != length || input.read() != -1) {
                failure(protocol, 2, "Invalid request frame");
                return;
            }
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            render(text, protocol);
        } catch (LimitExceeded exception) {
            failure(protocol, 3, "Image limit exceeded");
        } catch (Exception | OutOfMemoryError exception) {
            failure(protocol, 5, "Rendering failed");
        }
    }

    /** 仅接受显式闭合的单一 UML 图块，拒绝其他图类型并固定类图布局后端。 */
    private static void render(String text, DataOutputStream protocol) throws IOException {
        var start = START.matcher(text);
        var end = END.matcher(text);
        if (!start.find() || !end.find() || start.start() >= end.start() || start.find() || end.find()) {
            failure(protocol, 1, "One complete UML block required");
            return;
        }
        SourceStringReader reader = new SourceStringReader(text);
        if (reader.getBlocks().size() != 1) {
            failure(protocol, 2, "One UML block required");
            return;
        }
        Diagram diagram = reader.getBlocks().get(0).getDiagram();
        if (diagram instanceof PSystemError error) {
            // 只返回错误行号，语法信息可能包含用户文本，禁止直接回传或记录。
            int line = error.getLineLocation() == null ? 0 : error.getLineLocation().getPosition() + 1;
            failure(protocol, 1, "Syntax error at line " + line);
            return;
        }
        if (diagram instanceof ClassDiagram classes) {
            classes.setUseElk(false);
            classes.setUseSmetana(true);
        } else if (!(diagram instanceof SequenceDiagram)) {
            failure(protocol, 2, "Only sequence and class diagrams supported");
            return;
        }
        TitledDiagram titled = (TitledDiagram) diagram;
        PixelLimitedScale scale = new PixelLimitedScale(titled.getScale(), titled.getSkinParam().getDpi());
        // 上游在计算缩放后创建并裁切画布，必须在缩放回调内阻止超限分配。
        titled.setScale(scale);
        BoundedPng output = new BoundedPng();
        ImageData metadata = diagram.exportDiagram(output, 0, new FileFormatOption(FileFormat.PNG));
        if (scale.exceeded) {
            // 上游会捕获渲染异常并生成错误图片，仍须将已标记的限额映射为状态 3。
            failure(protocol, 3, "Image dimensions exceeded");
            return;
        }
        if (metadata.getStatus() >= 400 || metadata.getRootCause() != null || diagram.getWarningOrError() != null
                || metadata.getWarningOrError() != null) {
            failure(protocol, 5, "Diagram could not be rendered without errors");
            return;
        }
        byte[] png = output.bytes();
        protocol.writeByte(0);
        protocol.writeInt(png.length);
        protocol.write(png);
        protocol.flush();
    }

    /** 失败帧始终使用固定短文本，协议之外不再输出内容。 */
    private static void failure(DataOutputStream protocol, int status, String message) {
        try {
            byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
            protocol.writeByte(status);
            protocol.writeInt(bytes.length);
            protocol.write(bytes);
            protocol.flush();
        } catch (IOException ignored) {
            // IDE 取消时可能已关闭管道，独立进程直接结束即可。
        }
    }

    /** 在上游同一次导出内按真实逻辑尺寸、缩放和 DPI 校验目标画布，不修改原始缩放语义。 */
    private static final class PixelLimitedScale implements Scale {
        /** 用户原始缩放可为空，此时保持 1 倍；DPI 与导出器使用的皮肤设置一致。 */
        private final Scale delegate;
        private final int dpi;
        /** 上游捕获异常后仍需区分资源限额与其他导出失败。 */
        private boolean exceeded;

        private PixelLimitedScale(Scale delegate, int dpi) {
            this.delegate = delegate;
            this.dpi = dpi;
        }

        /** 与固定引擎按相同运算顺序计算像素，并在其整数转换、裁切和画布分配之前拒绝超限。 */
        @Override
        public double getScale(double width, double height) {
            double factor = delegate == null ? 1 : delegate.getScale(width, height);
            double effective = factor * dpi / 96.0;
            double pixelWidth = width * effective;
            double pixelHeight = height * effective;
            if (!Double.isFinite(pixelWidth) || !Double.isFinite(pixelHeight)
                    || pixelWidth < 1 || pixelHeight < 1 || pixelWidth >= MAX_SIDE + 1.0
                    || pixelHeight >= MAX_SIDE + 1.0 || (long) (int) pixelWidth * (int) pixelHeight > MAX_PIXELS) {
                exceeded = true;
                throw new IllegalArgumentException("Image dimensions exceeded");
            }
            // 保留上游向零截断为整数像素的边界，缩小后的合规图不会被逻辑尺寸误拒。
            return factor;
        }
    }

    /** 在写 PNG 头时校验实际像素尺寸，整个输出不会超过 8 MiB。 */
    private static final class BoundedPng extends OutputStream {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private boolean checked;

        @Override
        public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            if ((long) buffer.size() + length > MAX_PNG) {
                throw new LimitExceeded();
            }
            buffer.write(bytes, offset, length);
            if (!checked && buffer.size() >= 24) {
                ByteBuffer header = ByteBuffer.wrap(buffer.toByteArray());
                int width = header.getInt(16);
                int height = header.getInt(20);
                if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE || (long) width * height > MAX_PIXELS) {
                    throw new LimitExceeded();
                }
                checked = true;
            }
        }

        byte[] bytes() { return buffer.toByteArray(); }
    }

    /** 使用独立异常区分资源限额与上游语法、布局错误。 */
    private static final class LimitExceeded extends IOException { }
}
