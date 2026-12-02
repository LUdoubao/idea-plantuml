package com.github.ideaplantuml;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;

import javax.swing.JPanel;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * 高清预览画布：按逻辑倍率与设备 DPI 重新绘制 SVG 缓存，负责视图模式、滚动锚点与位图预算。
 * 所有 Swing 状态只在 EDT 读写；SVG 解析与绘制只在单线程执行器内串行执行。
 */
final class PreviewCanvas extends JPanel {
    /** 手动缩放步进与上下限；自动模式不受该下限约束，保证极窄窗口仍能适应宽度。 */
    private static final double ZOOM_STEP = 1.25;
    private static final double MIN_MANUAL_ZOOM = 0.25;
    private static final double MAX_MANUAL_ZOOM = 4.0;
    /** 适应宽度时为滚动条与边框预留的水平空间，左右各 8 个逻辑像素。 */
    private static final int WIDTH_MARGIN = 16;
    /** 垂直滚动条出现后需要 100 毫秒尾部防抖，避免宽度反馈抖动。 */
    private static final int FIT_DEBOUNCE_MILLIS = 100;
    private static final int MAX_SIDE = RendererClient.MAX_SIDE;
    private static final long MAX_PIXELS = RendererClient.MAX_PIXELS;

    /** 视图模式；手动模式在窗口变化和内容更新后都保持已选倍率。 */
    enum Mode {
        FIT_WIDTH, MANUAL
    }

    /** 一次绘制请求的不可变快照；generation 用于丢弃过期结果。 */
    private record RenderRequest(long revision, byte[] bytes, Mode mode, double manualZoom,
                                 int viewportWidth, double deviceScale, long generation) {
    }

    /** 缓存身份包含文档修订、视图代次、逻辑倍率与设备 DPI。 */
    private record CacheKey(long revision, double zoom, double deviceScale) {
    }

    private final Object renderLock = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "PlantUML preview canvas");
        thread.setDaemon(true);
        return thread;
    });
    private final Timer fitDebounce = new Timer(FIT_DEBOUNCE_MILLIS, event -> requestRender());
    /** 当前图形源与修订跨线程读取，写入只发生在 EDT。 */
    private volatile byte[] source;
    private volatile long sourceRevision;
    /** 最后一次成功解析的文档只由 EDT 替换，后台绘制读取时保持强引用。 */
    private volatile SafeSvgDocument document;
    private volatile long documentRevision = -1;
    private double naturalWidth;
    private double naturalHeight;
    private BufferedImage cache;
    private CacheKey cacheKey;
    private Mode mode = Mode.FIT_WIDTH;
    private double zoom = 1.0;
    private long appliedRevision = -1;
    private long viewGeneration;
    private RenderRequest queued;
    private boolean rendering;
    private volatile boolean disposed;
    private boolean limited;
    private int lastViewportWidth = -1;
    private Consumer<String> statusReporter = message -> {
    };
    private IntConsumer zoomReporter = percent -> {
    };
    /** 是否处于左键拖动平移中；只在 EDT 读写，避免后台发布与手势交叉移动视口。 */
    private boolean panning;
    /** 左键按下的画布坐标，作为拖动位移的固定锚点，避免逐次累加造成跟手偏移。 */
    private Point panAnchor;
    /** 左键按下时的视口左上角位置，拖动时由该位置减去鼠标位移得到目标位置。 */
    private Point panOrigin;

    PreviewCanvas() {
        setOpaque(true);
        setBackground(Color.WHITE);
        setFocusable(false);
        fitDebounce.setRepeats(false);
        installPanning();
    }

    /** 状态栏回报；只接收固定文案，不携带源文档内容。 */
    void setStatusReporter(Consumer<String> reporter) {
        statusReporter = reporter;
    }

    /** 倍率变化回报，供工具栏更新百分比。 */
    void setZoomReporter(IntConsumer reporter) {
        zoomReporter = reporter;
    }

    /** 接收已规范化的 SVG 字节；内容更新后保持当前模式与手动倍率。 */
    void setSvg(byte[] normalized) {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (disposed || normalized == null) {
            return;
        }
        source = normalized;
        sourceRevision++;
        requestRender();
    }

    /** 无图形时清空画布，缩放按钮由编辑器依据 {@link #hasDocument()} 禁用。 */
    void clearDocument() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        source = null;
        sourceRevision++;
        document = null;
        documentRevision = -1;
        naturalWidth = 0;
        naturalHeight = 0;
        cache = null;
        cacheKey = null;
        limited = false;
        // 清空后旧请求结果必须失效，避免迟到的后台绘制把已清空的画布重新填满。
        synchronized (renderLock) {
            viewGeneration++;
            queued = null;
        }
        updatePreferredSize();
        repaint();
    }

    boolean hasDocument() {
        return naturalWidth > 0;
    }

    /** 是否最后一次绘制触发了像素预算降采样。 */
    boolean isLimited() {
        return limited;
    }

    int zoomPercent() {
        return (int) Math.round(zoom * 100);
    }

    /** 放大一级并进入手动模式；放大前记录视口中心对应的图形坐标。 */
    void zoomIn() {
        setManualZoom(zoom * ZOOM_STEP);
    }

    /** 缩小一级并进入手动模式。 */
    void zoomOut() {
        setManualZoom(zoom / ZOOM_STEP);
    }

    /** 恢复到 100%，同样进入手动模式。 */
    void actualSize() {
        setManualZoom(1.0);
    }

    /** 切换回自动适应宽度；倍率由当前视口宽度重新计算。 */
    void fitWidth() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        mode = Mode.FIT_WIDTH;
        requestRender();
    }

    /** 隐藏时释放像素缓存，只保留当前图形源与最后一次成功文档。 */
    void releaseCache() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        cache = null;
        cacheKey = null;
        repaint();
    }

    /** 重新显示时直接重绘缓存；没有缓存则立即请求一次高清绘制。 */
    void restoreView() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (cache == null) {
            requestRender();
        } else {
            repaint();
        }
    }

    /** 视口尺寸变化且处于自动模式时，延迟重算适应宽度。 */
    void viewportChanged() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        int width = viewportWidth();
        if (mode == Mode.FIT_WIDTH && width != lastViewportWidth) {
            lastViewportWidth = width;
            fitDebounce.restart();
        }
    }

    /**
     * 安装左键拖动平移：同一个适配器同时作为鼠标监听与鼠标移动监听。
     * 拖动只移动滚动视口，不调用 {@link #requestRender()}，因此不改变倍率、视图模式或渲染代次。
     */
    private void installPanning() {
        MouseAdapter panGesture = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent event) {
                // 只接受左键且内容确实溢出视口：空画布或无溢出的图形不进入拖动，避免无效手势抢占点击。
                if (!SwingUtilities.isLeftMouseButton(event) || !canPan()) {
                    return;
                }
                JViewport viewport = viewport();
                if (viewport == null) {
                    return;
                }
                panning = true;
                panAnchor = event.getPoint();
                panOrigin = viewport.getViewPosition();
                // 按下即切为移动光标，向用户确认当前手势是平移而不是重新渲染或缩放。
                setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
            }

            @Override
            public void mouseDragged(MouseEvent event) {
                if (!panning) {
                    return;
                }
                if (panAnchor == null || panOrigin == null) {
                    // 锚点缺失说明拖动状态已被释放清理，直接退出而不是按无效坐标移动视口。
                    panning = false;
                    return;
                }
                panTo(panOrigin.x - (event.getX() - panAnchor.x),
                        panOrigin.y - (event.getY() - panAnchor.y));
            }

            @Override
            public void mouseReleased(MouseEvent event) {
                if (!SwingUtilities.isLeftMouseButton(event)) {
                    return;
                }
                if (panning) {
                    panning = false;
                    panAnchor = null;
                    panOrigin = null;
                }
                // 松手后按当前位置重新判定光标：溢出区域仍是手掌，移出或无溢出时恢复默认。
                updatePanCursor(event.getPoint());
            }

            @Override
            public void mouseMoved(MouseEvent event) {
                updatePanCursor(event.getPoint());
            }

            @Override
            public void mouseEntered(MouseEvent event) {
                updatePanCursor(event.getPoint());
            }

            @Override
            public void mouseExited(MouseEvent event) {
                // 拖出组件时左键仍按住，保留移动光标；否则移出即恢复默认，避免手掌残留在组件外。
                if (!panning) {
                    resetPanCursor();
                }
            }
        };
        addMouseListener(panGesture);
        addMouseMotionListener(panGesture);
    }

    /**
     * 是否可平移：存在已解析文档，且首选尺寸在任一方向大于视口可见范围。
     * 适应宽度时横向通常不溢出，长图仍可纵向拖动；手动放大后两个方向都可能可拖动。
     */
    private boolean canPan() {
        if (naturalWidth < 1 || naturalHeight < 1) {
            return false;
        }
        JViewport viewport = viewport();
        if (viewport == null) {
            return false;
        }
        Dimension preferred = getPreferredSize();
        Dimension extent = viewport.getExtentSize();
        return preferred.width > extent.width || preferred.height > extent.height;
    }

    /**
     * 按当前位置刷新手势光标：拖动中保持移动光标，可平移区域显示手掌，其余恢复默认。
     * 光标只是交互提示，不参与布局、缩放或渲染判定。
     */
    private void updatePanCursor(Point point) {
        if (panning) {
            setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
            return;
        }
        if (canPan() && point != null && contains(point)) {
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        } else {
            resetPanCursor();
        }
    }

    /** 恢复组件默认光标；释放或移出后避免残留手掌与移动样式。 */
    private void resetPanCursor() {
        setCursor(Cursor.getDefaultCursor());
    }

    /**
     * 将视口移到目标位置，并按“首选尺寸 − 视口范围”对 X/Y 夹取，防止拖出空白。
     * 夹取下限固定为 0，避免负坐标把图形拖离可视区域。
     */
    private void panTo(int x, int y) {
        JViewport viewport = viewport();
        if (viewport == null) {
            return;
        }
        Dimension preferred = getPreferredSize();
        Dimension extent = viewport.getExtentSize();
        int maxX = Math.max(0, preferred.width - extent.width);
        int maxY = Math.max(0, preferred.height - extent.height);
        int clampedX = Math.max(0, Math.min(x, maxX));
        int clampedY = Math.max(0, Math.min(y, maxY));
        viewport.setViewPosition(new Point(clampedX, clampedY));
    }

    /** 标签释放后拒绝新任务并丢弃执行器；已排队的后台结果由 generation 判定失效。 */
    void dispose() {
        disposed = true;
        fitDebounce.stop();
        // 释放后组件不再接收鼠标事件，主动清理拖动状态与光标，避免旧锚点或手掌光标残留。
        panning = false;
        panAnchor = null;
        panOrigin = null;
        resetPanCursor();
        executor.shutdownNow();
        synchronized (renderLock) {
            queued = null;
        }
    }

    /** 手动倍率变化：保存视口中心，更新尺寸后按同一图形坐标恢复滚动位置。 */
    private void setManualZoom(double value) {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (!hasDocument()) {
            return;
        }
        double clamped = Math.max(MIN_MANUAL_ZOOM, Math.min(MAX_MANUAL_ZOOM, value));
        JViewport viewport = viewport();
        double centerX = 0.5;
        double centerY = 0.5;
        if (viewport != null && getWidth() > 0 && getHeight() > 0) {
            var position = viewport.getViewPosition();
            var extent = viewport.getExtentSize();
            centerX = (position.x + extent.width / 2.0) / getWidth();
            centerY = (position.y + extent.height / 2.0) / getHeight();
        }
        mode = Mode.MANUAL;
        zoom = clamped;
        updatePreferredSize();
        revalidate();
        requestRender();
        double anchorX = centerX;
        double anchorY = centerY;
        SwingUtilities.invokeLater(() -> restoreCenter(anchorX, anchorY));
        zoomReporter.accept(zoomPercent());
    }

    /** 重新定位滚动位置并夹取到合法范围；图形小于视口时保持左上角。 */
    private void restoreCenter(double centerX, double centerY) {
        JViewport viewport = viewport();
        if (viewport == null) {
            return;
        }
        // 布局尚未完成时组件宽度仍是旧值，使用首选尺寸保证锚点按新倍率计算。
        int width = getPreferredSize().width;
        int height = getPreferredSize().height;
        var extent = viewport.getExtentSize();
        int x = (int) Math.round(centerX * width - extent.width / 2.0);
        int y = (int) Math.round(centerY * height - extent.height / 2.0);
        x = Math.max(0, Math.min(x, Math.max(0, width - extent.width)));
        y = Math.max(0, Math.min(y, Math.max(0, height - extent.height)));
        viewport.setViewPosition(new java.awt.Point(x, y));
    }

    /** 收集一次绘制快照；同一时刻只保留一个执行任务和一个最新请求。 */
    private void requestRender() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (disposed || source == null) {
            return;
        }
        // 手动倍率、文档修订和 DPI 都未变化时，缓存仍然有效，只需重绘。
        if (mode == Mode.MANUAL && cache != null && cacheKey != null
                && cacheKey.revision() == sourceRevision
                && Math.abs(cacheKey.zoom() - zoom) < 1e-6
                && Math.abs(cacheKey.deviceScale() - deviceScale()) < 1e-6) {
            repaint();
            return;
        }
        RenderRequest request;
        synchronized (renderLock) {
            viewGeneration++;
            queued = new RenderRequest(sourceRevision, source, mode, zoom, viewportWidth(), deviceScale(),
                    viewGeneration);
            if (rendering) {
                return;
            }
            rendering = true;
            request = queued;
            queued = null;
        }
        lastViewportWidth = request.viewportWidth();
        executor.execute(() -> drain(request));
    }

    /** 串行消费最新请求；过期请求不会发布结果，也不会重复绘制。 */
    private void drain(RenderRequest first) {
        RenderRequest request = first;
        while (true) {
            if (request != null) {
                render(request);
            }
            synchronized (renderLock) {
                request = queued;
                queued = null;
                if (request == null) {
                    rendering = false;
                    return;
                }
            }
        }
    }

    /** 在后台解析 SVG 并按物理像素预算绘制；完成后回到 EDT 原子替换缓存。 */
    private void render(RenderRequest request) {
        if (disposed || !isCurrent(request.generation())) {
            return;
        }
        SafeSvgDocument parsed;
        try {
            if (request.revision() == documentRevision && document != null) {
                parsed = document;
            } else {
                parsed = SafeSvgDocument.parse(request.bytes());
            }
        } catch (SafeSvgDocument.SvgException exception) {
            publish(request, null, 0, 0, null, 0, false, exception.getMessage());
            return;
        } catch (RuntimeException | OutOfMemoryError exception) {
            publish(request, null, 0, 0, null, 0, false, "预览生成失败，请编辑文档后重试");
            return;
        }
        double width = parsed.width();
        double height = parsed.height();
        double targetZoom = request.mode() == Mode.FIT_WIDTH
                ? fitZoom(width, request.viewportWidth()) : request.manualZoom();
        if (targetZoom <= 0) {
            // 视口尚无有效宽度时不计算倍率，等显示或布局变化后重算。
            publish(request, parsed, width, height, null, 0, false, null);
            return;
        }
        double logicalWidth = width * targetZoom;
        double logicalHeight = height * targetZoom;
        // 物理像素只用于采样密度，逻辑倍率与完整图形保持不变。
        double scaleDown = 1.0;
        double physicalWidth = logicalWidth * request.deviceScale();
        double physicalHeight = logicalHeight * request.deviceScale();
        if (physicalWidth > MAX_SIDE) {
            scaleDown = Math.min(scaleDown, MAX_SIDE / physicalWidth);
        }
        if (physicalHeight > MAX_SIDE) {
            scaleDown = Math.min(scaleDown, MAX_SIDE / physicalHeight);
        }
        if (physicalWidth * physicalHeight * scaleDown * scaleDown > MAX_PIXELS && physicalWidth > 0
                && physicalHeight > 0) {
            scaleDown = Math.min(scaleDown, Math.sqrt(MAX_PIXELS / (physicalWidth * physicalHeight)));
        }
        int pixelWidth = Math.max(1, (int) Math.round(physicalWidth * scaleDown));
        int pixelHeight = Math.max(1, (int) Math.round(physicalHeight * scaleDown));
        boolean downsampled = scaleDown < 0.999;
        BufferedImage image;
        try {
            image = new BufferedImage(pixelWidth, pixelHeight, BufferedImage.TYPE_INT_ARGB);
            parsed.render(image);
        } catch (SafeSvgDocument.SvgException exception) {
            publish(request, null, 0, 0, null, 0, false, exception.getMessage());
            return;
        } catch (RuntimeException | OutOfMemoryError exception) {
            publish(request, null, 0, 0, null, 0, false, "预览生成失败，请编辑文档后重试");
            return;
        }
        publish(request, parsed, width, height, image, targetZoom, downsampled, null);
    }

    /** 适应宽度倍率；可用宽度不足一像素时不计算。 */
    private static double fitZoom(double naturalWidth, int viewportWidth) {
        double usable = viewportWidth - WIDTH_MARGIN;
        if (usable < 1 || naturalWidth < 1) {
            return -1;
        }
        return usable / naturalWidth;
    }

    /** 发布前核对代次，确保新倍率或新文档不会被旧缓存覆盖。 */
    private boolean isCurrent(long generation) {
        synchronized (renderLock) {
            return !disposed && generation == viewGeneration;
        }
    }

    /** 在 EDT 原子替换图形、尺寸与缓存，并回报状态和倍率。 */
    private void publish(RenderRequest request, SafeSvgDocument parsed, double width, double height,
                         BufferedImage image, double targetZoom, boolean downsampled, String error) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed || !isCurrent(request.generation())) {
                return;
            }
            if (error != null) {
                statusReporter.accept((hasDocument() ? "上次结果 · " : "") + error);
                return;
            }
            document = parsed;
            documentRevision = request.revision();
            naturalWidth = width;
            naturalHeight = height;
            boolean newDocument = appliedRevision != request.revision();
            appliedRevision = request.revision();
            if (image != null) {
                cache = image;
                cacheKey = new CacheKey(request.revision(), targetZoom, request.deviceScale());
                zoom = targetZoom;
                limited = downsampled;
                statusReporter.accept(downsampled ? "预览分辨率受限" : "预览已更新");
                zoomReporter.accept(zoomPercent());
            }
            updatePreferredSize();
            revalidate();
            repaint();
            if (newDocument) {
                JViewport viewport = viewport();
                if (viewport != null) {
                    viewport.setViewPosition(new java.awt.Point(0, 0));
                }
            }
        }, ModalityState.any());
    }

    /** 画布首选尺寸严格等于自然尺寸乘以当前逻辑倍率，长宽同一倍率。 */
    private void updatePreferredSize() {
        if (naturalWidth < 1 || naturalHeight < 1) {
            setPreferredSize(new Dimension(1, 1));
            return;
        }
        setPreferredSize(new Dimension(Math.max(1, (int) Math.ceil(naturalWidth * zoom)),
                Math.max(1, (int) Math.ceil(naturalHeight * zoom))));
    }

    /** 仅读取逻辑视口与设备变换快照，不在 EDT 做任何解析或位图分配。 */
    @Override
    protected void paintComponent(Graphics graphics) {
        super.paintComponent(graphics);
        if (cache == null || naturalWidth < 1 || naturalHeight < 1) {
            return;
        }
        Graphics2D copy = (Graphics2D) graphics.create();
        try {
            copy.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            copy.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            copy.drawImage(cache, 0, 0, Math.max(1, (int) Math.ceil(naturalWidth * zoom)),
                    Math.max(1, (int) Math.ceil(naturalHeight * zoom)), null);
        } finally {
            copy.dispose();
        }
    }

    /** 设备缩放来自当前图形配置；未显示时按 1 倍处理。 */
    private double deviceScale() {
        GraphicsConfiguration configuration = getGraphicsConfiguration();
        if (configuration == null) {
            return 1.0;
        }
        AffineTransform transform = configuration.getDefaultTransform();
        return Math.max(1.0, Math.max(transform.getScaleX(), transform.getScaleY()));
    }

    /** 视口宽度；尚未放入滚动容器时退回组件自身宽度。 */
    private int viewportWidth() {
        JViewport viewport = viewport();
        return viewport == null ? getWidth() : viewport.getExtentSize().width;
    }

    /** 当前滚动视口；不依赖编辑器内部结构，便于隐藏和释放。 */
    private JViewport viewport() {
        return (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, this);
    }
}
