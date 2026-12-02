package com.github.ideaplantuml;

import com.github.weisj.jsvg.SVGDocument;
import com.intellij.ui.svg.JSvgDocumentFactoryKt;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 受控 SVG 文档：先做安全规范化，再由目标 SDK 的 JSVG 实现绘制。
 * 所有 JSVG 操作（解析与绘制）都必须由调用方的单线程执行器串行触发，本类不自行创建线程。
 */
final class SafeSvgDocument {
    /** 规范化输入与输出的字节上限，与渲染子进程的 SVG 帧上限一致。 */
    static final int MAX_BYTES = 2 * 1024 * 1024;
    private final SVGDocument document;
    private final double width;
    private final double height;

    private SafeSvgDocument(SVGDocument document, double width, double height) {
        this.document = document;
        this.width = width;
        this.height = height;
    }

    /** 图形自然宽度（逻辑像素），由 SVG 根元素的 width/height 或 viewBox 决定。 */
    double width() {
        return width;
    }

    /** 图形自然高度（逻辑像素）。 */
    double height() {
        return height;
    }

    /**
     * 将原始 SVG 规范化为只含静态绘图内容的等价文档。
     *
     * @param raw 渲染子进程返回的原始 SVG 字节
     * @return 规范化后的 SVG 字节，可直接交给 JSVG
     * @throws SvgException 含外部资源、可执行内容或超出结构/资源上限时抛出固定分类提示
     */
    static byte[] sanitize(byte[] raw) throws SvgException {
        if (raw == null || raw.length < 1 || raw.length > MAX_BYTES) {
            throw new SvgException("SVG 内容超出安全上限");
        }
        Element root = parseXml(raw);
        normalize(root);
        Stats stats = new Stats();
        validate(root, 1, stats);
        validateReferences(root);
        return serialize(root);
    }

    /**
     * 使用目标 SDK 的 JSVG 工厂建立可绘制文档。
     *
     * @param normalized {@link #sanitize(byte[])} 的输出
     * @throws SvgException 文档无法解析或自然尺寸超出像素预算时抛出
     */
    static SafeSvgDocument parse(byte[] normalized) throws SvgException {
        if (normalized == null || normalized.length < 1 || normalized.length > MAX_BYTES) {
            throw new SvgException("SVG 内容超出安全上限");
        }
        try {
            SVGDocument document = new SVGDocument(JSvgDocumentFactoryKt.createJSvgDocument(normalized));
            float width = document.size().getWidth() > 0 ? (float) document.size().getWidth() : -1;
            float height = document.size().getHeight() > 0 ? (float) document.size().getHeight() : -1;
            if (width < 1 || height < 1 || width > RendererClient.MAX_SIDE || height > RendererClient.MAX_SIDE
                    || (long) width * (long) height > RendererClient.MAX_PIXELS) {
                throw new SvgException("SVG 图形尺寸超出安全上限");
            }
            return new SafeSvgDocument(document, width, height);
        } catch (SvgException exception) {
            throw exception;
        } catch (RuntimeException | OutOfMemoryError exception) {
            // 上游解析异常可能携带文档片段，只发布固定分类提示。
            throw new SvgException("SVG 内容无法安全解析");
        }
    }

    /**
     * 把整个图形按目标位图尺寸重新绘制；缓存位图由调用方按 DPI 与倍率决定。
     * 白底只作为透明区域的底色，SVG 自身的显式背景仍然生效。
     */
    void render(BufferedImage target) throws SvgException {
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, target.getWidth(), target.getHeight());
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            // 以自然尺寸为坐标系缩放到位图，保证长宽同一倍率、不拉伸。
            graphics.scale(target.getWidth() / width, target.getHeight() / height);
            document.render(null, graphics);
        } catch (RuntimeException | OutOfMemoryError exception) {
            throw new SvgException("SVG 图形绘制失败");
        } finally {
            graphics.dispose();
        }
    }

    /** 规范化失败统一使用该异常，消息本身即固定分类提示，不携带文档内容。 */
    static final class SvgException extends Exception {
        SvgException(String message) {
            super(message);
        }
    }

    /** 允许出现的绘图元素；其余元素一律拒绝，避免解析器接触非绘图能力。 */
    private static final Set<String> ELEMENTS = Set.of(
            "svg", "g", "defs", "rect", "circle", "ellipse", "line", "polyline", "polygon", "path",
            "text", "tspan", "textPath", "linearGradient", "radialGradient", "stop", "clipPath", "mask",
            "marker", "use", "image", "filter", "feBlend", "feColorMatrix", "feComponentTransfer",
            "feFuncA", "feFuncR", "feFuncG", "feFuncB", "feComposite", "feFlood", "feGaussianBlur",
            "feMerge", "feMergeNode", "feOffset", "feTile", "feTurbulence", "feMorphology",
            "feDisplacementMap", "feDropShadow", "feConvolveMatrix", "feDiffuseLighting",
            "feSpecularLighting", "feDistantLight", "fePointLight", "feSpotLight");
    /** 静态绘图属性白名单；事件属性、xml:base 与未知元数据不会进入输出。 */
    private static final Set<String> ATTRIBUTES = Set.of(
            "x", "y", "width", "height", "rx", "ry", "r", "cx", "cy", "x1", "y1", "x2", "y2", "points",
            "d", "pathLength", "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width",
            "stroke-opacity", "stroke-dasharray", "stroke-dashoffset", "stroke-linecap", "stroke-linejoin",
            "stroke-miterlimit", "opacity", "transform", "font-family", "font-size", "font-weight",
            "font-style", "font-variant", "text-anchor", "textLength", "lengthAdjust", "letter-spacing",
            "word-spacing", "baseline-shift", "dominant-baseline", "alignment-baseline", "visibility",
            "clip-path", "clip-rule", "mask", "filter", "marker-start", "marker-mid", "marker-end",
            "id", "class", "style", "version", "viewBox", "preserveAspectRatio", "zoomAndPan",
            "gradientUnits", "gradientTransform", "spreadMethod", "offset", "stop-color", "stop-opacity",
            "clipPathUnits", "maskUnits", "maskContentUnits", "markerWidth", "markerHeight", "markerUnits",
            "refX", "refY", "orient", "filterUnits", "primitiveUnits", "in", "in2", "result", "type",
            "values", "tableValues", "slope", "intercept", "amplitude", "exponent", "operator", "k1",
            "k2", "k3", "k4", "scale", "xChannelSelector", "yChannelSelector", "stdDeviation", "radius",
            "dx", "dy", "mode", "baseFrequency", "numOctaves", "seed", "stitchTiles", "bias", "targetX",
            "targetY", "kernelMatrix", "order", "divisor", "kernelUnitLength", "preserveAlpha",
            "surfaceScale", "diffuseConstant", "specularConstant", "specularExponent",
            "limitingConeAngle", "pointsAtX", "pointsAtY", "pointsAtZ", "z", "azimuth", "elevation",
            "color", "color-interpolation", "color-interpolation-filters", "shape-rendering",
            "image-rendering", "text-rendering", "overflow", "transform-origin", "href", "xml:space");
    /** 内联样式只保留静态绘图声明，其余声明静默丢弃。 */
    private static final Set<String> STYLE_PROPERTIES = Set.of(
            "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width", "stroke-opacity",
            "stroke-dasharray", "stroke-dashoffset", "stroke-linecap", "stroke-linejoin",
            "stroke-miterlimit", "opacity", "color", "background", "background-color", "font-family",
            "font-size", "font-weight", "font-style", "font-variant", "text-anchor", "letter-spacing",
            "word-spacing", "visibility", "clip-path", "clip-rule", "mask", "filter", "transform",
            "stop-color", "stop-opacity", "marker-start", "marker-mid", "marker-end");
    /** 只在这些元素内部允许文本节点，避免把任意文本注入结构。 */
    private static final Set<String> TEXTUAL = Set.of("text", "tspan", "textPath");
    private static final int MAX_ELEMENTS = 20_000;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_ATTRIBUTES_PER_ELEMENT = 64;
    private static final int MAX_ATTRIBUTES_TOTAL = 100_000;
    private static final int MAX_PATH_COMMANDS = 200_000;
    private static final int MAX_TEXT_CHARS = 256 * 1024;
    private static final int MAX_IMAGE_SIDE = 2048;
    private static final long MAX_IMAGE_PIXELS = 1_000_000;
    private static final int MAX_IMAGE_BYTES = 1024 * 1024;
    private static final int MAX_REFERENCE_DEPTH = 32;
    private static final Pattern LOCAL_URL = Pattern.compile("url\\(\\s*#([A-Za-z0-9_.:-]+)\\s*\\)");
    /** 匹配任意 url(...) 取值，用于拒绝非本地引用。 */
    private static final Pattern ANY_URL = Pattern.compile("(?i)url\\(([^)]*)\\)");
    private static final Pattern DATA_PNG = Pattern.compile("^data:image/png;base64,", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH_COMMAND = Pattern.compile("[A-Za-z]");

    /** 一次规范化过程中的累计计数，任一上限命中即整体失败。 */
    private static final class Stats {
        private int elements;
        private int attributes;
        private int pathCommands;
        private int textChars;
        private long imageBytes;
        private long imagePixels;
    }

    /** 关闭全部外部解析能力；安全选项无法生效时直接失败，而不是降级解析。 */
    private static Element parseXml(byte[] raw) throws SvgException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            DocumentBuilder builder = factory.newDocumentBuilder();
            // 即使解析器内部仍尝试解析外部系统标识，也从解析器入口拒绝。
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("external entity rejected");
            });
            builder.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) {
                    // 警告不改变文档结构，保持可继续解析。
                }

                @Override
                public void error(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            });
            Document document = builder.parse(new ByteArrayInputStream(raw));
            Element root = document.getDocumentElement();
            if (root == null || !"svg".equals(localName(root))) {
                throw new SvgException("SVG 内容无法安全解析");
            }
            return root;
        } catch (SvgException exception) {
            throw exception;
        } catch (Exception exception) {
            // 解析异常可能包含文档片段或外部路径，对外只给固定提示。
            throw new SvgException("SVG 内容无法安全解析");
        }
    }

    /** 删除元数据与注释、解包链接元素；链接只保留子图形，不再具备导航能力。 */
    private static void normalize(Element parent) throws SvgException {
        List<Node> children = new ArrayList<>();
        NodeList list = parent.getChildNodes();
        for (int index = 0; index < list.getLength(); index++) {
            children.add(list.item(index));
        }
        for (Node child : children) {
            if (child.getNodeType() == Node.COMMENT_NODE || child.getNodeType() == Node.PROCESSING_INSTRUCTION_NODE) {
                parent.removeChild(child);
                continue;
            }
            if (child.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            Element element = (Element) child;
            String name = localName(element);
            if ("title".equals(name) || "desc".equals(name) || "style".equals(name)) {
                parent.removeChild(element);
                continue;
            }
            if ("a".equals(name)) {
                // 先清理链接内部的元数据，再把子节点提升到父级并丢弃链接本身。
                normalize(element);
                while (element.getFirstChild() != null) {
                    parent.insertBefore(element.getFirstChild(), element);
                }
                parent.removeChild(element);
                continue;
            }
            normalize(element);
        }
    }

    /** 结构校验：元素、属性、文本、路径和引用都必须在白名单与预算内。 */
    private static void validate(Element element, int depth, Stats stats) throws SvgException {
        if (depth > MAX_DEPTH) {
            throw new SvgException("SVG 结构深度超出安全上限");
        }
        String name = localName(element);
        if (!ELEMENTS.contains(name)) {
            throw new SvgException("SVG 包含不受支持的绘图元素");
        }
        stats.elements++;
        if (stats.elements > MAX_ELEMENTS) {
            throw new SvgException("SVG 元素数量超出安全上限");
        }
        sanitizeAttributes(element, stats);
        if ("image".equals(name)) {
            validateImage(element, stats);
        }
        NodeList children = element.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            Node child = children.item(index);
            if (child.getNodeType() == Node.ELEMENT_NODE) {
                validate((Element) child, depth + 1, stats);
            } else if (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE) {
                String text = child.getNodeValue();
                if (text == null || text.isBlank()) {
                    continue;
                }
                if (!TEXTUAL.contains(name)) {
                    throw new SvgException("SVG 包含不受支持的文本内容");
                }
                stats.textChars += text.length();
                if (stats.textChars > MAX_TEXT_CHARS) {
                    throw new SvgException("SVG 文本总量超出安全上限");
                }
            }
        }
    }

    /** 逐个属性校验命名空间与取值；未知属性被移除而不是放行。 */
    private static void sanitizeAttributes(Element element, Stats stats) throws SvgException {
        NamedNodeMap attributes = element.getAttributes();
        List<Attr> removals = new ArrayList<>();
        int count = 0;
        for (int index = 0; index < attributes.getLength(); index++) {
            Attr attribute = (Attr) attributes.item(index);
            String local = attribute.getLocalName() == null ? attribute.getName() : attribute.getLocalName();
            String namespace = attribute.getNamespaceURI();
            if (XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(namespace)) {
                continue;
            }
            if (XMLConstants.XML_NS_URI.equals(namespace)) {
                if ("space".equals(local)) {
                    count++;
                    continue;
                }
                removals.add(attribute);
                continue;
            }
            if ("http://www.w3.org/1999/xlink".equals(namespace)) {
                if ("href".equals(local)) {
                    // image 额外放行受限 PNG data URI，其余只允许本文档内的 #片段引用。
                    if (!isAllowedHref(element, attribute.getValue())) {
                        throw new SvgException("SVG 引用了外部资源");
                    }
                    count++;
                    continue;
                }
                removals.add(attribute);
                continue;
            }
            if (namespace != null) {
                removals.add(attribute);
                continue;
            }
            if (local.toLowerCase(Locale.ROOT).startsWith("on")) {
                throw new SvgException("SVG 包含可执行事件属性");
            }
            if ("style".equals(local)) {
                String style = sanitizeStyle(attribute.getValue());
                if (style.isEmpty()) {
                    removals.add(attribute);
                } else {
                    attribute.setValue(style);
                    count++;
                }
                continue;
            }
            if ("href".equals(local)) {
                // 与 xlink:href 共用同一判定：image 可指向受限 PNG data URI。
                if (!isAllowedHref(element, attribute.getValue())) {
                    throw new SvgException("SVG 引用了外部资源");
                }
                count++;
                continue;
            }
            if (!ATTRIBUTES.contains(local)) {
                removals.add(attribute);
                continue;
            }
            count++;
        }
        for (Attr attribute : removals) {
            removeAttribute(element, attribute);
        }
        if (count > MAX_ATTRIBUTES_PER_ELEMENT) {
            throw new SvgException("SVG 单元素属性数量超出安全上限");
        }
        stats.attributes += count;
        if (stats.attributes > MAX_ATTRIBUTES_TOTAL) {
            throw new SvgException("SVG 属性总量超出安全上限");
        }
        String path = element.getAttribute("d");
        if (!path.isEmpty()) {
            Matcher matcher = PATH_COMMAND.matcher(path);
            int commands = 0;
            while (matcher.find()) {
                commands++;
            }
            stats.pathCommands += commands;
            if (stats.pathCommands > MAX_PATH_COMMANDS) {
                throw new SvgException("SVG 路径命令总量超出安全上限");
            }
        }
    }

    /** 属性只能整体删除，避免对命名空间属性使用错误的重载。 */
    private static void removeAttribute(Element element, Attr attribute) {
        if (attribute.getNamespaceURI() == null) {
            element.removeAttribute(attribute.getName());
        } else {
            element.removeAttributeNS(attribute.getNamespaceURI(), attribute.getLocalName());
        }
    }

    /** 逐条解析内联样式；含导入、转义或非本地 url() 的声明直接拒绝。 */
    private static String sanitizeStyle(String value) throws SvgException {
        StringBuilder result = new StringBuilder();
        for (String declaration : splitDeclarations(value)) {
            int colon = declaration.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String property = declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String content = declaration.substring(colon + 1).trim();
            if (!STYLE_PROPERTIES.contains(property) || content.isEmpty()) {
                continue;
            }
            String lower = content.toLowerCase(Locale.ROOT);
            if (lower.contains("@import") || lower.contains("expression(") || content.indexOf('\\') >= 0) {
                throw new SvgException("SVG 内联样式包含不受支持的内容");
            }
            // 任何 url(...) 都必须是本地片段引用，避免样式携带网络或本地文件访问。
            Matcher url = ANY_URL.matcher(content);
            while (url.find()) {
                String target = url.group(1).trim();
                if (target.length() < 2 || target.charAt(0) != '#') {
                    throw new SvgException("SVG 内联样式引用了外部资源");
                }
            }
            if (!result.isEmpty()) {
                result.append(';');
            }
            result.append(property).append(':').append(content);
        }
        return result.toString();
    }

    /** 按分号和括号层级拆分声明，逗号等值内容不会被误拆。 */
    private static List<String> splitDeclarations(String value) throws SvgException {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int parentheses = 0;
        char quote = 0;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (quote != 0) {
                current.append(character);
                if (character == quote) {
                    quote = 0;
                }
                continue;
            }
            if (character == '\'' || character == '"') {
                quote = character;
                current.append(character);
                continue;
            }
            if (character == '(') {
                parentheses++;
            } else if (character == ')') {
                parentheses--;
                if (parentheses < 0) {
                    throw new SvgException("SVG 内联样式格式无效");
                }
            } else if (character == ';' && parentheses == 0) {
                result.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(character);
        }
        if (quote != 0 || parentheses != 0) {
            throw new SvgException("SVG 内联样式格式无效");
        }
        result.add(current.toString());
        return result;
    }

    /** 片段引用只允许 #id 形式；空值或外部 URI 一律视为不安全。 */
    private static boolean isLocalReference(String value) {
        return value != null && value.length() > 1 && value.charAt(0) == '#'
                && value.indexOf(' ') < 0 && value.indexOf('\t') < 0 && value.indexOf('\n') < 0;
    }

    /**
     * href 取值判定：默认只接受 #片段引用；image 元素额外放行受限 PNG data URI。
     * data URI 的具体编码长度、像素与尺寸上限由 {@link #validateImage} 统一执行，
     * 因此这里必须先放行，否则该校验分支永远不会被执行。
     */
    private static boolean isAllowedHref(Element element, String value) throws SvgException {
        if (isLocalReference(value)) {
            return true;
        }
        if ("image".equals(localName(element)) && value != null && value.regionMatches(true, 0, "data:", 0, 5)) {
            if (!DATA_PNG.matcher(value).find()) {
                throw new SvgException("SVG 内嵌图片仅支持 PNG");
            }
            return true;
        }
        return false;
    }

    /** 内嵌图片仅接受受限 PNG data URI，并累计编码长度与像素总量。 */
    private static void validateImage(Element element, Stats stats) throws SvgException {
        String href = element.getAttribute("href");
        if (href.isEmpty()) {
            href = element.getAttributeNS("http://www.w3.org/1999/xlink", "href");
        }
        if (href.isEmpty()) {
            return;
        }
        if (!DATA_PNG.matcher(href).find()) {
            throw new SvgException("SVG 内嵌图片仅支持 PNG");
        }
        String encoded = href.substring(href.indexOf(',') + 1);
        stats.imageBytes += encoded.length();
        if (stats.imageBytes > MAX_IMAGE_BYTES) {
            throw new SvgException("SVG 内嵌图片数据超出安全上限");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException exception) {
            throw new SvgException("SVG 内嵌图片数据无法解析");
        }
        ImageReader reader = ImageIO.getImageReadersByFormatName("PNG").next();
        try (MemoryCacheImageInputStream stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(stream, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > MAX_IMAGE_SIDE || height > MAX_IMAGE_SIDE) {
                throw new SvgException("SVG 内嵌图片尺寸超出安全上限");
            }
            stats.imagePixels += (long) width * height;
            if (stats.imagePixels > MAX_IMAGE_PIXELS) {
                throw new SvgException("SVG 内嵌图片像素总量超出安全上限");
            }
        } catch (SvgException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new SvgException("SVG 内嵌图片无法安全解析");
        } finally {
            reader.dispose();
        }
    }

    /** 校验所有 #id 引用存在，并限制 use/href 引用链深度与循环。 */
    private static void validateReferences(Element root) throws SvgException {
        Map<String, Element> ids = new HashMap<>();
        collectIds(root, ids);
        validateReferenceExistence(root, ids);
        Map<String, String> links = new HashMap<>();
        collectLinks(root, links);
        for (Map.Entry<String, String> entry : links.entrySet()) {
            String current = entry.getKey();
            Set<String> visited = new HashSet<>();
            int depth = 0;
            while (current != null) {
                if (!visited.add(current)) {
                    throw new SvgException("SVG 引用了循环图形");
                }
                depth++;
                if (depth > MAX_REFERENCE_DEPTH) {
                    throw new SvgException("SVG 引用层级超出安全上限");
                }
                current = links.get(current);
            }
        }
    }

    /** 递归收集 id；重复 id 由引用存在性校验按普通键处理，不影响安全边界。 */
    private static void collectIds(Element element, Map<String, Element> ids) {
        String id = element.getAttribute("id");
        if (!id.isEmpty()) {
            ids.putIfAbsent(id, element);
        }
        NodeList children = element.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            if (children.item(index).getNodeType() == Node.ELEMENT_NODE) {
                collectIds((Element) children.item(index), ids);
            }
        }
    }

    /** 递归校验 url(#id) 与 href="#id" 都指向本文档内存在的 id。 */
    private static void validateReferenceExistence(Element element, Map<String, Element> ids) throws SvgException {
        NamedNodeMap attributes = element.getAttributes();
        for (int index = 0; index < attributes.getLength(); index++) {
            Attr attribute = (Attr) attributes.item(index);
            String value = attribute.getValue();
            if (value == null) {
                continue;
            }
            Matcher matcher = LOCAL_URL.matcher(value);
            while (matcher.find()) {
                if (!ids.containsKey(matcher.group(1))) {
                    throw new SvgException("SVG 引用了不存在的本地图形");
                }
            }
            if ("href".equals(attribute.getLocalName() == null ? attribute.getName() : attribute.getLocalName())
                    && isLocalReference(value) && !ids.containsKey(value.substring(1))) {
                throw new SvgException("SVG 引用了不存在的本地图形");
            }
        }
        NodeList children = element.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            if (children.item(index).getNodeType() == Node.ELEMENT_NODE) {
                validateReferenceExistence((Element) children.item(index), ids);
            }
        }
    }

    /** 记录 id 到 href 目标的有向边，用于缺失循环与深度校验。 */
    private static void collectLinks(Element element, Map<String, String> links) {
        String id = element.getAttribute("id");
        String href = element.getAttribute("href");
        if (href.isEmpty()) {
            href = element.getAttributeNS("http://www.w3.org/1999/xlink", "href");
        }
        if (!id.isEmpty() && isLocalReference(href)) {
            links.put(id, href.substring(1));
        }
        NodeList children = element.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            if (children.item(index).getNodeType() == Node.ELEMENT_NODE) {
                collectLinks((Element) children.item(index), links);
            }
        }
    }

    /** 重新序列化规范化 DOM；不使用原始字节，避免夹带注释、处理指令或 DTD。 */
    private static byte[] serialize(Element root) throws SvgException {
        try {
            TransformerFactory factory = TransformerFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            Transformer transformer = factory.newTransformer();
            transformer.setOutputProperty(OutputKeys.METHOD, "xml");
            transformer.setOutputProperty(OutputKeys.ENCODING, StandardCharsets.UTF_8.name());
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            transformer.setOutputProperty(OutputKeys.INDENT, "no");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            transformer.transform(new DOMSource(root), new StreamResult(output));
            byte[] bytes = output.toByteArray();
            if (bytes.length < 1 || bytes.length > MAX_BYTES) {
                throw new SvgException("SVG 规范化结果超出安全上限");
            }
            return bytes;
        } catch (SvgException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new SvgException("SVG 内容无法安全解析");
        }
    }

    /** 命名空间感知解析后取本地名；无命名空间时回退到限定名。 */
    private static String localName(Element element) {
        String local = element.getLocalName();
        return local == null ? element.getNodeName() : local;
    }
}
