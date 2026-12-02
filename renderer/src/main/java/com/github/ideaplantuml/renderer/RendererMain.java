package com.github.ideaplantuml.renderer;

import net.sourceforge.plantuml.FileFormat;
import net.sourceforge.plantuml.FileFormatOption;
import net.sourceforge.plantuml.Scale;
import net.sourceforge.plantuml.SourceStringReader;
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
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 单请求无界面进程；在任何 PlantUML 解析之前核验沙箱，stdout 只写协议帧。 */
public final class RendererMain {
    /** 与 IDE 端保持一致的帧上限；任何一端调整都必须同步升级协议版本。 */
    private static final int MAGIC = 0x50554D4C;
    private static final short VERSION = 2;
    private static final int MAX_INPUT = 256 * 1024;
    private static final int MAX_SVG = 2 * 1024 * 1024;
    private static final int MAX_PNG = 8 * 1024 * 1024;
    private static final int MAX_ERROR = 4096;
    private static final int MAX_SIDE = 4096;
    private static final long MAX_PIXELS = 8_000_000;
    private static final byte PURPOSE_PREVIEW = 0;
    private static final byte PURPOSE_EXPORT = 1;
    private static final byte FORMAT_SVG = 1;
    private static final byte FORMAT_PNG = 2;
    private static final Pattern START = Pattern.compile("(?im)^\\s*@startuml(?:[ \\t]+[^\\r\\n]*)?[ \\t]*$");
    private static final Pattern END = Pattern.compile("(?im)^\\s*@enduml[ \\t]*$");
    /** SVG 根元素只出现在文件开头附近，扫描窗口足以覆盖全部根属性。 */
    private static final int SVG_HEADER_WINDOW = 8 * 1024;
    private static final Pattern SVG_TAG = Pattern.compile("<svg\\b[^>]*>");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\b(\\w+)\\s*=\\s*(\"[^\"]*\"|'[^']*')");

    private RendererMain() {
    }

    /** 消费一个完整请求帧并退出；诊断流不包含用户源文档或上游异常消息。 */
    public static void main(String[] args) {
        DataOutputStream protocol = new DataOutputStream(System.out);
        // 隔离上游库可能产生的控制台输出，防止其插入二进制帧。
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(new PrintStream(OutputStream.nullOutputStream()));
        ImageIO.setUseCache(false);
        Request request = null;
        try {
            // 先读取有界请求头，沙箱仍在任何 PlantUML 解析之前核验，并让失败帧带回请求身份。
            request = readRequest(new DataInputStream(System.in));
            if (request == null) {
                failure(protocol, null, 6, 0, "Invalid request frame");
                return;
            }
            if (SecurityUtils.getSecurityProfile() != SecurityProfile.SANDBOX) {
                failure(protocol, request, 4, 0, "Sandbox required");
                return;
            }
            render(request, protocol);
        } catch (LimitExceeded exception) {
            failure(protocol, request, 3, 0, "Image limit exceeded");
        } catch (IOException exception) {
            // 截断或尾随数据属于协议错误，不应被误报为渲染失败。
            failure(protocol, request, 6, 0, "Invalid request frame");
        } catch (Exception | OutOfMemoryError exception) {
            failure(protocol, request, 5, 0, "Rendering failed");
        }
    }

    /** 读取并校验请求头；任何未知组合都在解析引擎之前拒绝。 */
    private static Request readRequest(DataInputStream input) throws IOException {
        int magic = input.readInt();
        short version = input.readShort();
        long requestId = input.readLong();
        int purpose = input.readUnsignedByte();
        int format = input.readUnsignedByte();
        int page = input.readUnsignedShort();
        int pngScale = input.readUnsignedByte();
        int length = input.readInt();
        Request request = new Request(requestId, purpose, format, page, pngScale);
        if (magic != MAGIC || version != VERSION || requestId < 1 || page != 0
                || purpose < PURPOSE_PREVIEW || purpose > PURPOSE_EXPORT
                || format < FORMAT_SVG || format > FORMAT_PNG
                || length < 1 || length > MAX_INPUT) {
            return null;
        }
        // 预览只允许未缩放的 SVG；PNG 只在导出时出现且倍率限定 1 至 3。
        if (purpose == PURPOSE_PREVIEW && (format != FORMAT_SVG || pngScale != 1)) {
            return null;
        }
        if (format == FORMAT_SVG && pngScale != 1 || format == FORMAT_PNG && (pngScale < 1 || pngScale > 3)) {
            return null;
        }
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length || input.read() != -1) {
            return null;
        }
        request.source = bytes;
        return request;
    }

    /** 仅接受显式闭合的单一 UML 图块，拒绝其他图类型并固定类图布局后端。 */
    private static void render(Request request, DataOutputStream protocol) throws IOException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(request.source)).toString();
        } catch (java.nio.charset.CharacterCodingException exception) {
            failure(protocol, request, 2, 0, "Invalid UTF-8 source");
            return;
        }
        var start = START.matcher(text);
        var end = END.matcher(text);
        if (!start.find() || !end.find() || start.start() >= end.start() || start.find() || end.find()) {
            failure(protocol, request, 1, 0, "One complete UML block required");
            return;
        }
        SourceStringReader reader = new SourceStringReader(text);
        if (reader.getBlocks().size() != 1) {
            failure(protocol, request, 2, 0, "One UML block required");
            return;
        }
        Diagram diagram = reader.getBlocks().get(0).getDiagram();
        if (diagram instanceof PSystemError error) {
            // 只返回错误行号，语法信息可能包含用户文本，禁止直接回传或记录。
            int line = error.getLineLocation() == null ? 0 : error.getLineLocation().getPosition() + 1;
            failure(protocol, request, 1, line, "Syntax error at line " + line);
            return;
        }
        if (diagram instanceof ClassDiagram classes) {
            classes.setUseElk(false);
            classes.setUseSmetana(true);
        } else if (!(diagram instanceof SequenceDiagram)) {
            failure(protocol, request, 2, 0, "Only sequence and class diagrams supported");
            return;
        }
        TitledDiagram titled = (TitledDiagram) diagram;
        boolean png = request.format == FORMAT_PNG;
        // 关闭源码元数据并保持非交互；SVG 与 PNG 共用同一安全输出策略。
        FileFormatOption option = new FileFormatOption(png ? FileFormat.PNG : FileFormat.SVG, false);
        BoundedOutput output = new BoundedOutput(png ? MAX_PNG : MAX_SVG);
        int width;
        int height;
        if (png) {
            PixelLimitedScale scale = new PixelLimitedScale(titled.getScale(), titled.getSkinParam().getDpi(),
                    request.pngScale);
            // 上游在计算缩放后创建并裁切画布，必须在缩放回调内阻止超限分配。
            titled.setScale(scale);
            ImageData metadata;
            try {
                metadata = diagram.exportDiagram(output, 0, option);
            } catch (IllegalArgumentException exception) {
                // 上游可能把缩放限额异常包装成错误图；限额标记仍应映射为资源超限。
                if (scale.exceeded) {
                    failure(protocol, request, 3, 0, "Image dimensions exceeded");
                    return;
                }
                throw exception;
            }
            if (scale.exceeded) {
                // 上游会捕获渲染异常并生成错误图片，仍须将已标记的限额映射为状态 3。
                failure(protocol, request, 3, 0, "Image dimensions exceeded");
                return;
            }
            if (hasError(diagram, metadata)) {
                failure(protocol, request, 5, 0, "Diagram could not be rendered without errors");
                return;
            }
            width = scale.width;
            height = scale.height;
        } else {
            ImageData metadata = diagram.exportDiagram(output, 0, option);
            if (hasError(diagram, metadata)) {
                failure(protocol, request, 5, 0, "Diagram could not be rendered without errors");
                return;
            }
            // SVG 的自然尺寸以输出根元素的实际 width/height 或 viewBox 为准。
            float[] size = readSvgSize(output.bytes());
            if (size == null) {
                failure(protocol, request, 5, 0, "Invalid SVG rendering");
                return;
            }
            if (size[0] < 0) {
                failure(protocol, request, 3, 0, "Image dimensions exceeded");
                return;
            }
            width = (int) size[0];
            height = (int) size[1];
        }
        byte[] payload = output.bytes();
        if (payload.length < 1 || payload.length > (png ? MAX_PNG : MAX_SVG)
                || width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE
                || (long) width * height > MAX_PIXELS) {
            failure(protocol, request, 3, 0, "Image dimensions exceeded");
            return;
        }
        success(protocol, request, width, height, payload);
    }

    /** 上游导出结果同时检查状态码、根因和图示告警，避免把错误图当作成功帧返回。 */
    private static boolean hasError(Diagram diagram, ImageData metadata) {
        return metadata.getStatus() >= 400 || metadata.getRootCause() != null
                || diagram.getWarningOrError() != null || metadata.getWarningOrError() != null;
    }

    /** 从 SVG 根元素解析自然尺寸，尺寸缺失时回退到 viewBox，避免沿用位图 DPI 公式。 */
    private static float[] readSvgSize(byte[] bytes) {
        String head = new String(bytes, 0, Math.min(bytes.length, SVG_HEADER_WINDOW), StandardCharsets.UTF_8);
        Matcher tag = SVG_TAG.matcher(head);
        if (!tag.find()) {
            return null;
        }
        String widthText = null;
        String heightText = null;
        Matcher attributes = ATTRIBUTE.matcher(tag.group());
        while (attributes.find()) {
            String name = attributes.group(1).toLowerCase(Locale.ROOT);
            String value = attributes.group(2);
            value = value.substring(1, value.length() - 1);
            if (name.equals("width")) {
                widthText = value;
            } else if (name.equals("height")) {
                heightText = value;
            }
        }
        float width = parseLength(widthText);
        float height = parseLength(heightText);
        if (width > 0 && height > 0) {
            return validSize(width, height);
        }
        Matcher attributesAgain = ATTRIBUTE.matcher(tag.group());
        while (attributesAgain.find()) {
            if (!"viewbox".equals(attributesAgain.group(1).toLowerCase(Locale.ROOT))) {
                continue;
            }
            String value = attributesAgain.group(2);
            String[] parts = value.substring(1, value.length() - 1).trim().split("[ \\t,]+");
            if (parts.length == 4) {
                float boxWidth = parseLength(parts[2]);
                float boxHeight = parseLength(parts[3]);
                if (boxWidth > 0 && boxHeight > 0) {
                    return validSize(boxWidth, boxHeight);
                }
            }
        }
        return null;
    }

    /** 去掉可选的 px 单位；百分比等无法确定绝对尺寸的形式直接拒绝。 */
    private static float parseLength(String value) {
        if (value == null) {
            return -1;
        }
        String text = value.trim().toLowerCase(Locale.ROOT);
        if (text.endsWith("px")) {
            text = text.substring(0, text.length() - 2).trim();
        }
        try {
            float result = Float.parseFloat(text);
            return Float.isFinite(result) ? result : -1;
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    /** 自然尺寸必须有限正值并落在统一像素预算内；超限返回负值标记，与无法解析区分。 */
    private static float[] validSize(float width, float height) {
        if (width < 1 || height < 1 || width > MAX_SIDE + 1.0 || height > MAX_SIDE + 1.0
                || (double) width * height > MAX_PIXELS) {
            return new float[]{-1, -1};
        }
        return new float[]{width, height};
    }

    /** 成功帧按固定字段顺序输出，客户端据此校验身份、格式、尺寸和载荷。 */
    private static void success(DataOutputStream protocol, Request request, int width, int height, byte[] payload) {
        try {
            writeHeader(protocol, request, 0, width, height, 0);
            protocol.writeInt(payload.length);
            protocol.write(payload);
            protocol.flush();
        } catch (IOException ignored) {
            // IDE 取消时可能已关闭管道，独立进程直接结束即可。
        }
    }

    /** 失败帧始终使用固定短文本，协议之外不再输出内容。 */
    private static void failure(DataOutputStream protocol, Request request, int status, int errorLine, String message) {
        try {
            byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_ERROR) {
                bytes = "Rendering failed".getBytes(StandardCharsets.UTF_8);
            }
            writeHeader(protocol, request, status, 0, 0, errorLine);
            protocol.writeInt(bytes.length);
            protocol.write(bytes);
            protocol.flush();
        } catch (IOException ignored) {
            // IDE 取消时可能已关闭管道，独立进程直接结束即可。
        }
    }

    /** 响应头回显请求身份；请求无效时以 0 占位，客户端会拒绝该帧。 */
    private static void writeHeader(DataOutputStream protocol, Request request, int status, int width, int height,
                                    int errorLine) throws IOException {
        protocol.writeInt(MAGIC);
        protocol.writeShort(VERSION);
        protocol.writeLong(request == null ? 0 : request.requestId);
        protocol.writeByte(status);
        protocol.writeByte(request == null ? 0 : request.format);
        protocol.writeShort(0);
        protocol.writeByte(request == null ? 0 : request.pngScale);
        protocol.writeInt(width);
        protocol.writeInt(height);
        protocol.writeInt(errorLine);
    }

    /** 一次请求的只读描述；source 在完整读取后一次性赋值。 */
    private static final class Request {
        private final long requestId;
        private final int purpose;
        private final int format;
        private final int page;
        private final int pngScale;
        private byte[] source;

        private Request(long requestId, int purpose, int format, int page, int pngScale) {
            this.requestId = requestId;
            this.purpose = purpose;
            this.format = format;
            this.page = page;
            this.pngScale = pngScale;
        }
    }

    /** 在上游同一次导出内按真实逻辑尺寸、缩放和 DPI 校验目标画布，不修改原始缩放语义。 */
    private static final class PixelLimitedScale implements Scale {
        /** 用户原始缩放可为空，此时保持 1 倍；DPI 与导出器使用的皮肤设置一致。 */
        private final Scale delegate;
        private final int dpi;
        /** 用户选择的导出倍率，独立于预览倍率。 */
        private final int multiplier;
        /** 上游捕获异常后仍需区分资源限额与其他导出失败。 */
        private boolean exceeded;
        private int width;
        private int height;

        private PixelLimitedScale(Scale delegate, int dpi, int multiplier) {
            this.delegate = delegate;
            this.dpi = dpi;
            this.multiplier = multiplier;
        }

        /** 与固定引擎按相同运算顺序计算像素，并在其整数转换、裁切和画布分配之前拒绝超限。 */
        @Override
        public double getScale(double width, double height) {
            double factor = delegate == null ? 1 : delegate.getScale(width, height);
            double scaled = factor * multiplier;
            double effective = scaled * dpi / 96.0;
            double pixelWidth = width * effective;
            double pixelHeight = height * effective;
            if (!Double.isFinite(pixelWidth) || !Double.isFinite(pixelHeight)
                    || pixelWidth < 1 || pixelHeight < 1 || pixelWidth >= MAX_SIDE + 1.0
                    || pixelHeight >= MAX_SIDE + 1.0 || (long) (int) pixelWidth * (int) pixelHeight > MAX_PIXELS) {
                exceeded = true;
                throw new IllegalArgumentException("Image dimensions exceeded");
            }
            this.width = (int) pixelWidth;
            this.height = (int) pixelHeight;
            // 保留上游向零截断为整数像素的边界，缩小后的合规图不会被逻辑尺寸误拒。
            return scaled;
        }
    }

    /** 有界输出缓冲；写满上限即失败，避免上游无限扩张内存。 */
    private static final class BoundedOutput extends OutputStream {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final int limit;

        private BoundedOutput(int limit) {
            this.limit = limit;
        }

        @Override
        public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            if ((long) buffer.size() + length > limit) {
                throw new LimitExceeded();
            }
            buffer.write(bytes, offset, length);
        }

        byte[] bytes() {
            return buffer.toByteArray();
        }
    }

    /** 使用独立异常区分资源限额与上游语法、布局错误。 */
    private static final class LimitExceeded extends IOException {
    }
}
