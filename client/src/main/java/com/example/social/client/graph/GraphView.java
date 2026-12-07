package com.example.social.client.graph;

import com.example.social.shared.dto.GraphDataDto;
import javafx.geometry.VPos;
import javafx.scene.Cursor;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Label;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.paint.Paint;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.TextAlignment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Полотно з графом підписок: вузли кольору своєї спільноти, ребра FOLLOWS.
 * Підписки всередині спільноти малюються її кольором, а підписки між спільнотами — ледь
 * помітними сірими лініями (їх можна сховати). Над кожною спільнотою — її підпис.
 *
 * <p>Режим «Лише спільноти» показує загальну картину: кожна спільнота — один кружок, а товщина
 * лінії між кружками — скільки підписок їх пов'язує.
 *
 * <p>Колесо миші — масштаб відносно курсора, перетягування — зсув, клік — вибір вузла,
 * подвійний клік — «відкрити» вузол (обробник задає контролер).
 */
public class GraphView extends Region {

    private static final Color OUTGOING = Color.web("#1D9BF0");   // на кого підписаний вибраний
    private static final Color INCOMING = Color.web("#00BA7C");   // хто підписаний на вибраного
    private static final double MIN_ZOOM = 0.3;
    /** Прозорість підписок усередині спільноти і між спільнотами. */
    private static final double INNER_ALPHA = 0.22;
    private static final double BRIDGE_ALPHA = 0.06;
    /** «Лише спільноти»: без наведення в кожної спільноти видно стільки її найсильніших зв'язків. */
    private static final int MAIN_PARTNERS = 2;
    /** «Лише спільноти»: скільки найсильніших зв'язків підписано числом без наведення. */
    private static final int TOP_LINK_LABELS = 5;
    private static final double MAX_ZOOM = 12;

    private final Canvas canvas = new Canvas();
    /** Невидима мітка зі стилем тексту поста: з неї береться колір тексту поточної теми. */
    private final Label textProbe = new Label();

    private List<GraphDataDto.Node> nodes = List.of();
    private int[][] edges = new int[0][];
    private double[][] positions = new double[0][];
    private Color[] colors = new Color[0];
    private int[] degree = new int[0];
    private List<Set<Integer>> neighbours = List.of();
    private final Map<Long, Integer> indexByUserId = new HashMap<>();
    /** true — обидва кінці ребра в одній спільноті. */
    private boolean[] inner = new boolean[0];

    /** Підписи спільнот (номер → текст); лише ці спільноти показуються в режимі «Лише спільноти». */
    private Map<Long, String> communityLabels = Map.of();
    /** Кружки спільнот: центр і радіус у координатах розкладки, перераховуються разом з позиціями. */
    private final Map<Long, Bubble> bubbles = new LinkedHashMap<>();
    /** Кількість підписок між парами спільнот (ключ — «менший номер:більший»). */
    private final Map<String, Link> links = new LinkedHashMap<>();

    private double baseScale = 1;
    private double scale = 1;
    private double offsetX;
    private double offsetY;
    private boolean fitted;

    private int hovered = -1;
    private int selected = -1;
    private Long highlightedCommunity;
    private boolean showLabels;
    private boolean showBridges = true;
    private boolean communityView;
    private Long hoveredCommunity;

    private double pressX;
    private double pressY;
    private boolean dragged;

    private Consumer<GraphDataDto.Node> onNodeSelected = node -> { };
    private Consumer<GraphDataDto.Node> onNodeOpened = node -> { };
    private Consumer<Long> onCommunityClicked = community -> { };

    /** Спільнота як один кружок: центр і радіус у координатах розкладки, розмір, частка «своїх» підписок. */
    private static final class Bubble {
        final long community;
        final Color color;
        double x;
        double y;
        double radius;
        /** Найвищий учасник (найменший y) — над ним стоїть підпис спільноти. */
        double top = Double.MAX_VALUE;
        int size;
        int innerEdges;
        int outerEdges;

        Bubble(long community, Color color) {
            this.community = community;
            this.color = color;
        }

        /** Частка підписок усередині спільноти серед усіх підписок, що її торкаються. */
        double innerShare() {
            int total = innerEdges + outerEdges;
            return total == 0 ? 0 : (double) innerEdges / total;
        }
    }

    private record Link(Bubble a, Bubble b, int[] count) {
    }

    public GraphView() {
        getStyleClass().add("graph-view");
        textProbe.getStyleClass().add("post-text");
        textProbe.setVisible(false);
        textProbe.setManaged(false);
        getChildren().addAll(textProbe, canvas);

        // Малюнок не виходить за межі панелі
        Rectangle clip = new Rectangle();
        clip.widthProperty().bind(widthProperty());
        clip.heightProperty().bind(heightProperty());
        setClip(clip);

        setOnScroll(this::handleScroll);
        setOnMousePressed(this::handlePressed);
        setOnMouseDragged(this::handleDragged);
        setOnMouseClicked(this::handleClicked);
        setOnMouseMoved(this::handleMoved);
    }

    // ===== Дані =====

    /**
     * @param positions координати з ForceLayout у просторі 0..ForceLayout.SIZE
     * @param colors    колір кожного вузла (в тому ж порядку, що nodes)
     */
    public void setGraph(List<GraphDataDto.Node> nodes, int[][] edges, double[][] positions, Color[] colors) {
        this.nodes = nodes;
        this.edges = edges;
        this.positions = positions;
        this.colors = colors;

        indexByUserId.clear();
        for (int i = 0; i < nodes.size(); i++) {
            indexByUserId.put(nodes.get(i).userId(), i);
        }
        degree = new int[nodes.size()];
        neighbours = new ArrayList<>();
        for (int i = 0; i < nodes.size(); i++) {
            neighbours.add(new HashSet<>());
        }
        inner = new boolean[edges.length];
        for (int k = 0; k < edges.length; k++) {
            int[] e = edges[k];
            degree[e[0]]++;
            degree[e[1]]++;
            neighbours.get(e[0]).add(e[1]);
            neighbours.get(e[1]).add(e[0]);
            Long a = nodes.get(e[0]).community();
            inner[k] = a != null && a.equals(nodes.get(e[1]).community());
        }
        computeBubbles();

        hovered = -1;
        selected = -1;
        fitted = false;
        requestLayout();
        redraw();
    }

    /** Нові координати (після «Інша розкладка»): вибір лишається, масштаб підганяється під новий граф. */
    public void setPositions(double[][] positions) {
        this.positions = positions;
        computeBubbles();
        fitToView();
        redraw();
    }

    /** Підписи спільнот: показуються над кластерами і в режимі «Лише спільноти». */
    public void setCommunityLabels(Map<Long, String> labels) {
        this.communityLabels = labels;
        computeBubbles();
        redraw();
    }

    /** Показувати підписки між різними спільнотами (сірі лінії). */
    public void setShowBridges(boolean showBridges) {
        this.showBridges = showBridges;
        redraw();
    }

    /** true — кожна спільнота як один кружок, лінії між ними — кількість підписок. */
    public void setCommunityView(boolean communityView) {
        this.communityView = communityView;
        hovered = -1;
        hoveredCommunity = null;
        if (communityView && selected >= 0) {
            select(-1);
        }
        redraw();
    }

    /** Клік по кружку спільноти в режимі «Лише спільноти». */
    public void setOnCommunityClicked(Consumer<Long> handler) {
        this.onCommunityClicked = handler;
    }

    public void setShowLabels(boolean showLabels) {
        this.showLabels = showLabels;
        redraw();
    }

    /** Підсвітити одну спільноту (решта блідне); null — зняти підсвітку. */
    public void setHighlightedCommunity(Long community) {
        this.highlightedCommunity = community;
        redraw();
    }

    public Long getHighlightedCommunity() {
        return highlightedCommunity;
    }

    public void setOnNodeSelected(Consumer<GraphDataDto.Node> handler) {
        this.onNodeSelected = handler;
    }

    public void setOnNodeOpened(Consumer<GraphDataDto.Node> handler) {
        this.onNodeOpened = handler;
    }

    /** Вибрати вузол за ID користувача і показати його в центрі. false — такого вузла немає. */
    public boolean selectUser(long userId) {
        Integer index = indexByUserId.get(userId);
        if (index == null) {
            return false;
        }
        if (communityView) {
            return false;   // у режимі «Лише спільноти» окремих вузлів не видно
        }
        select(index);
        offsetX = getWidth() / 2 - positions[index][0] * scale;
        offsetY = getHeight() / 2 - positions[index][1] * scale;
        redraw();
        return true;
    }

    /** Повернути початковий масштаб, щоб було видно весь граф. */
    public void fitToView() {
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        // Межі самого графа (розкладка буває ширшою, ніж вищою), плюс місце під підписи спільнот
        double minX = 0, minY = 0, maxX = ForceLayout.SIZE, maxY = ForceLayout.SIZE;
        if (positions.length > 0) {
            minX = Double.MAX_VALUE;
            minY = Double.MAX_VALUE;
            maxX = -Double.MAX_VALUE;
            maxY = -Double.MAX_VALUE;
            for (double[] p : positions) {
                minX = Math.min(minX, p[0]);
                minY = Math.min(minY, p[1]);
                maxX = Math.max(maxX, p[0]);
                maxY = Math.max(maxY, p[1]);
            }
        }
        double spanX = Math.max(maxX - minX, 1);
        double spanY = Math.max(maxY - minY, 1);
        double pad = 36;      // px: краї вузлів і кружків
        double padTop = 64;   // зверху більше місця — там підписи спільнот
        baseScale = Math.min((getWidth() - 2 * pad) / spanX, (getHeight() - pad - padTop) / spanY);
        baseScale = Math.max(baseScale, 0.01);
        scale = baseScale;
        offsetX = getWidth() / 2 - (minX + maxX) / 2 * scale;
        offsetY = (padTop + getHeight() - pad) / 2 - (minY + maxY) / 2 * scale;
        fitted = true;
        redraw();
    }

    // ===== Розмітка =====

    @Override
    protected void layoutChildren() {
        canvas.setWidth(getWidth());
        canvas.setHeight(getHeight());
        if (!fitted && !nodes.isEmpty() && getWidth() > 0 && getHeight() > 0) {
            fitToView();
        }
        redraw();
    }

    // ===== Миша =====

    private void handleScroll(ScrollEvent e) {
        if (e.getDeltaY() == 0) {
            return;
        }
        double factor = e.getDeltaY() > 0 ? 1.15 : 1 / 1.15;
        double next = Math.max(baseScale * MIN_ZOOM, Math.min(baseScale * MAX_ZOOM, scale * factor));
        factor = next / scale;
        // Масштаб відносно курсора: точка під мишею лишається на місці
        offsetX = e.getX() - (e.getX() - offsetX) * factor;
        offsetY = e.getY() - (e.getY() - offsetY) * factor;
        scale = next;
        redraw();
        e.consume();
    }

    private void handlePressed(MouseEvent e) {
        pressX = e.getX();
        pressY = e.getY();
        dragged = false;
    }

    private void handleDragged(MouseEvent e) {
        double dx = e.getX() - pressX;
        double dy = e.getY() - pressY;
        if (Math.abs(dx) + Math.abs(dy) > 2) {
            dragged = true;
        }
        offsetX += dx;
        offsetY += dy;
        pressX = e.getX();
        pressY = e.getY();
        setCursor(Cursor.MOVE);
        redraw();
    }

    private void handleClicked(MouseEvent e) {
        setCursor(hovered >= 0 ? Cursor.HAND : Cursor.DEFAULT);
        if (dragged || e.getButton() != MouseButton.PRIMARY) {
            return;
        }
        if (communityView) {
            Bubble bubble = hitBubble(e.getX(), e.getY());
            if (bubble != null) {
                onCommunityClicked.accept(bubble.community);
            }
            return;
        }
        int index = hit(e.getX(), e.getY());
        select(index);
        if (index >= 0 && e.getClickCount() == 2) {
            onNodeOpened.accept(nodes.get(index));
        }
    }

    private void handleMoved(MouseEvent e) {
        if (communityView) {
            Bubble bubble = hitBubble(e.getX(), e.getY());
            Long community = bubble == null ? null : bubble.community;
            if (!java.util.Objects.equals(community, hoveredCommunity)) {
                hoveredCommunity = community;
                setCursor(community != null ? Cursor.HAND : Cursor.DEFAULT);
                redraw();
            }
            return;
        }
        int index = hit(e.getX(), e.getY());
        if (index != hovered) {
            hovered = index;
            setCursor(index >= 0 ? Cursor.HAND : Cursor.DEFAULT);
            redraw();
        }
    }

    private void select(int index) {
        selected = index;
        onNodeSelected.accept(index >= 0 ? nodes.get(index) : null);
        redraw();
    }

    /** Найближчий вузол під курсором (з невеликим запасом), або -1. */
    private int hit(double x, double y) {
        int best = -1;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i < nodes.size(); i++) {
            double d = Math.hypot(screenX(i) - x, screenY(i) - y);
            if (d <= radius(i) + 4 && d < bestDistance) {
                best = i;
                bestDistance = d;
            }
        }
        return best;
    }

    /** Кружок спільноти під курсором (лише в режимі «Лише спільноти»). */
    private Bubble hitBubble(double x, double y) {
        Bubble best = null;
        for (Bubble b : bubbles.values()) {
            double d = Math.hypot(b.x * scale + offsetX - x, b.y * scale + offsetY - y);
            if (d <= bubbleRadius(b) && (best == null || b.size < best.size)) {
                best = b;
            }
        }
        return best;
    }

    // ===== Спільноти як кружки =====

    /** Центр, радіус і зв'язки кожної підписаної спільноти за поточними позиціями. */
    private void computeBubbles() {
        bubbles.clear();
        links.clear();
        if (nodes.isEmpty() || positions.length != nodes.size()) {
            return;
        }
        for (int i = 0; i < nodes.size(); i++) {
            Long c = nodes.get(i).community();
            if (c == null || !communityLabels.containsKey(c)) {
                continue;
            }
            int index = i;
            Bubble b = bubbles.computeIfAbsent(c, key -> new Bubble(key, colors[index]));
            b.x += positions[i][0];
            b.y += positions[i][1];
            b.size++;
        }
        for (Bubble b : bubbles.values()) {
            b.x /= b.size;
            b.y /= b.size;
        }
        for (int i = 0; i < nodes.size(); i++) {
            Bubble b = bubbleOf(i);
            if (b != null) {
                b.radius = Math.max(b.radius, Math.hypot(positions[i][0] - b.x, positions[i][1] - b.y));
                b.top = Math.min(b.top, positions[i][1]);
            }
        }
        for (int[] e : edges) {
            Bubble a = bubbleOf(e[0]);
            Bubble b = bubbleOf(e[1]);
            if (a != null && a == b) {
                a.innerEdges++;
                continue;
            }
            if (a != null) {
                a.outerEdges++;
            }
            if (b != null) {
                b.outerEdges++;
            }
            if (a != null && b != null) {
                Bubble first = a.community < b.community ? a : b;
                Bubble second = first == a ? b : a;
                links.computeIfAbsent(linkKey(first.community, second.community),
                        key -> new Link(first, second, new int[1])).count()[0]++;
            }
        }
    }

    private Bubble bubbleOf(int index) {
        Long c = nodes.get(index).community();
        return c == null ? null : bubbles.get(c);
    }

    /** Радіус кружка на екрані: трохи менший за «острівець» спільноти, але вміщує підпис. */
    private double bubbleRadius(Bubble b) {
        return Math.max(34, b.radius * scale * 0.7 + 6);   // не менше, ніж треба для підпису
    }

    // ===== Малювання =====

    private void redraw() {
        GraphicsContext g = canvas.getGraphicsContext2D();
        g.clearRect(0, 0, canvas.getWidth(), canvas.getHeight());
        if (nodes.isEmpty() || positions.length != nodes.size()) {
            return;
        }

        Color text = themeTextColor();
        Color background = themeBackground();
        if (communityView) {
            drawCommunities(g, text, background);
            return;
        }
        boolean focus = selected >= 0;
        Set<Integer> selectedNeighbours = focus ? neighbours.get(selected) : Set.of();

        // Ребра: спочатку між спільнотами (сірі, ледь помітні), потім усередині (колір спільноти);
        // ребра вибраного вузла — кольорові стрілки поверх усього
        for (int pass = 0; pass < 2; pass++) {
            boolean innerPass = pass == 1;
            if (!innerPass && !showBridges) {
                continue;
            }
            g.setLineWidth(innerPass ? 0.8 : 0.6);
            for (int k = 0; k < edges.length; k++) {
                int[] e = edges[k];
                if (inner[k] != innerPass || (focus && (e[0] == selected || e[1] == selected))) {
                    continue;
                }
                double alpha = innerPass ? INNER_ALPHA : BRIDGE_ALPHA;
                if (focus || (highlightedCommunity != null && !(inCommunity(e[0]) && inCommunity(e[1])))) {
                    alpha *= 0.35;
                } else if (highlightedCommunity != null) {
                    alpha = Math.min(1, alpha * 2);
                }
                Color base = innerPass ? colors[e[0]] : text;
                g.setStroke(base.deriveColor(0, 1, 1, alpha));
                g.strokeLine(screenX(e[0]), screenY(e[0]), screenX(e[1]), screenY(e[1]));
            }
        }
        if (focus) {
            for (int[] e : edges) {
                if (e[0] == selected) {
                    drawArrow(g, e[0], e[1], OUTGOING);
                } else if (e[1] == selected) {
                    drawArrow(g, e[0], e[1], INCOMING);
                }
            }
        }

        // Вузли
        for (int i = 0; i < nodes.size(); i++) {
            boolean dim = (focus && i != selected && !selectedNeighbours.contains(i))
                    || (highlightedCommunity != null && !inCommunity(i));
            double r = radius(i);
            g.setFill(dim ? colors[i].deriveColor(0, 0.5, 1, 0.25) : colors[i]);
            g.fillOval(screenX(i) - r, screenY(i) - r, 2 * r, 2 * r);
            if (!dim && background != null) {
                // тонка обвідка кольором фону: сусідні вузли не зливаються в пляму
                g.setStroke(background);
                g.setLineWidth(0.8);
                g.strokeOval(screenX(i) - r, screenY(i) - r, 2 * r, 2 * r);
            }
            if (i == selected || i == hovered) {
                g.setStroke(text);
                g.setLineWidth(i == selected ? 2.5 : 1.5);
                g.strokeOval(screenX(i) - r - 2, screenY(i) - r - 2, 2 * r + 4, 2 * r + 4);
            }
        }

        // Підписи: усі (якщо ввімкнено), вибраний з сусідами і вузол під курсором
        g.setFont(Font.font(11));
        g.setTextAlign(TextAlignment.LEFT);
        g.setTextBaseline(VPos.CENTER);
        g.setFill(text);
        for (int i = 0; i < nodes.size(); i++) {
            boolean label = showLabels || i == hovered || i == selected || selectedNeighbours.contains(i);
            if (label && !(highlightedCommunity != null && !inCommunity(i) && i != hovered)) {
                g.fillText(nodes.get(i).username(), screenX(i) + radius(i) + 4, screenY(i));
            }
        }

        // Підписи спільнот над їхніми кластерами
        if (!focus) {
            g.setFont(Font.font(null, FontWeight.BOLD, 13));
            g.setTextAlign(TextAlignment.CENTER);
            g.setTextBaseline(VPos.BOTTOM);
            for (Bubble b : bubbles.values()) {
                if (highlightedCommunity != null && highlightedCommunity != b.community) {
                    continue;
                }
                double x = b.x * scale + offsetX;
                double y = b.top * scale + offsetY - 14;
                haloText(g, communityLabels.get(b.community), x, y, text, background);
            }
        }
    }

    /**
     * «Лише спільноти»: кружок на спільноту, лінії між ними — кількість підписок.
     * Між спільнотами підписки є майже всюди, тож усі лінії разом — павутина. Тому без наведення
     * в кожної спільноти видно лише MAIN_PARTNERS найсильніших зв'язків («до кого вона тягнеться»),
     * а числа — на кількох найсильніших. Наведення чи клік на кружок показує всі зв'язки цієї
     * спільноти з числами. Товщина рахується від найслабшого до найсильнішого зв'язку, щоб різниця
     * була помітною, навіть коли кількості близькі.
     */
    private void drawCommunities(GraphicsContext g, Color text, Color background) {
        if (links.isEmpty()) {
            drawBubbles(g, text, background, null);
            return;
        }
        int max = links.values().stream().mapToInt(l -> l.count()[0]).max().orElse(1);
        int min = links.values().stream().mapToInt(l -> l.count()[0]).min().orElse(0);
        Set<Link> main = mainLinks();
        Long focus = hoveredCommunity != null ? hoveredCommunity : highlightedCommunity;
        // Лінії: від краю до краю кружків; товщина й насиченість ростуть з кількістю підписок
        List<Link> visible = new ArrayList<>();
        for (Link link : links.values()) {
            double share = max == min ? 1 : (double) (link.count()[0] - min) / (max - min);
            if (focus != null ? !touches(link, focus) : !main.contains(link)) {
                continue;
            }
            visible.add(link);
            double[] seg = segment(link);
            if (seg == null) {
                continue;
            }
            g.setStroke(text.deriveColor(0, 1, 1, 0.18 + 0.5 * share));
            g.setLineWidth(1.5 + 6 * share);
            g.beginPath();
            g.moveTo(seg[0], seg[1]);
            g.quadraticCurveTo(seg[2], seg[3], seg[4], seg[5]);
            g.stroke();
        }

        drawBubbles(g, text, background, focus);
        List<Link> strongest = visible.stream()
                .sorted((x, y) -> Integer.compare(y.count()[0], x.count()[0]))
                .limit(TOP_LINK_LABELS)
                .toList();

        // Числа: усі зв'язки вибраної спільноти, або кілька найсильніших
        g.setTextAlign(TextAlignment.CENTER);
        g.setTextBaseline(VPos.CENTER);
        g.setFont(Font.font(null, FontWeight.BOLD, 12));
        for (Link link : visible) {
            if (focus == null && !strongest.contains(link)) {
                continue;
            }
            double[] seg = segment(link);
            if (seg != null) {
                haloText(g, String.valueOf(link.count()[0]), seg[6], seg[7], text, background);
            }
        }
    }

    /** Для кожної спільноти — MAIN_PARTNERS її найсильніших зв'язків. */
    private Set<Link> mainLinks() {
        Set<Link> main = new HashSet<>();
        for (Bubble b : bubbles.values()) {
            links.values().stream()
                    .filter(link -> link.a() == b || link.b() == b)
                    .sorted((x, y) -> Integer.compare(y.count()[0], x.count()[0]))
                    .limit(MAIN_PARTNERS)
                    .forEach(main::add);
        }
        return main;
    }

    /** Кружки спільнот з підписами (спершу непрозорий фон, щоб крізь них не просвічували лінії). */
    private void drawBubbles(GraphicsContext g, Color text, Color background, Long focus) {
        for (Bubble b : bubbles.values()) {
            boolean dim = focus != null && focus != b.community && !links.containsKey(linkKey(b.community, focus));
            double r = bubbleRadius(b);
            double x = b.x * scale + offsetX;
            double y = b.y * scale + offsetY;
            if (background != null) {
                g.setFill(background);
                g.fillOval(x - r, y - r, 2 * r, 2 * r);
            }
            g.setFill(b.color.deriveColor(0, 1, 1, dim ? 0.1 : 0.3));
            g.fillOval(x - r, y - r, 2 * r, 2 * r);
            g.setStroke(b.color.deriveColor(0, 1, 1, dim ? 0.3 : 1));
            g.setLineWidth(focus != null && focus == b.community ? 3.5 : 2);
            g.strokeOval(x - r, y - r, 2 * r, 2 * r);
        }

        // Підписи в центрі кружків: номер і розмір, частка підписок усередині спільноти
        for (Bubble b : bubbles.values()) {
            double x = b.x * scale + offsetX;
            double y = b.y * scale + offsetY;
            g.setFont(Font.font(null, FontWeight.BOLD, 13));
            haloText(g, communityLabels.get(b.community), x, y - 8, text, background);
            g.setFont(Font.font(11));
            haloText(g, String.format(java.util.Locale.ROOT, "усередині %.0f%%", b.innerShare() * 100),
                    x, y + 9, text, background);
        }
    }

    private static boolean touches(Link link, Long community) {
        return community != null && (community == link.a().community || community == link.b().community);
    }

    private static String linkKey(long a, long b) {
        return Math.min(a, b) + ":" + Math.max(a, b);
    }

    /**
     * Лінія між краями двох кружків на екрані: {початок x, y, контрольна точка x, y, кінець x, y,
     * точка для числа x, y}; null — кружки торкаються. Якщо пряма проходила б під іншим кружком
     * (і здавалося б, що зв'язок іде через нього), лінія вигинається дугою в обхід.
     */
    private double[] segment(Link link) {
        double x1 = link.a().x * scale + offsetX;
        double y1 = link.a().y * scale + offsetY;
        double x2 = link.b().x * scale + offsetX;
        double y2 = link.b().y * scale + offsetY;
        double length = Math.hypot(x2 - x1, y2 - y1);
        double r1 = bubbleRadius(link.a());
        double r2 = bubbleRadius(link.b());
        if (length <= r1 + r2 + 4) {
            return null;
        }
        double nx = -(y2 - y1) / length;   // нормаль до прямої
        double ny = (x2 - x1) / length;
        double bend = bendAround(link, x1, y1, x2, y2, nx, ny, length);
        double cx = (x1 + x2) / 2 + nx * bend;
        double cy = (y1 + y2) / 2 + ny * bend;

        double d1 = Math.max(Math.hypot(cx - x1, cy - y1), 1e-9);
        double d2 = Math.max(Math.hypot(cx - x2, cy - y2), 1e-9);
        return new double[]{
                x1 + (cx - x1) / d1 * r1, y1 + (cy - y1) / d1 * r1,
                cx, cy,
                x2 + (cx - x2) / d2 * r2, y2 + (cy - y2) / d2 * r2,
                0.25 * x1 + 0.5 * cx + 0.25 * x2, 0.25 * y1 + 0.5 * cy + 0.25 * y2};
    }

    /**
     * Наскільки вигнути лінію (зсув контрольної точки вздовж нормалі), щоб вона не йшла під
     * чужими кружками. Пробує найменші вигини в обидва боки; 0 — пряма вже вільна.
     */
    private double bendAround(Link link, double x1, double y1, double x2, double y2,
                              double nx, double ny, double length) {
        List<Double> candidates = new ArrayList<>();
        candidates.add(0.0);
        for (Bubble b : bubbles.values()) {
            if (b == link.a() || b == link.b()) {
                continue;
            }
            double bx = b.x * scale + offsetX - x1;
            double by = b.y * scale + offsetY - y1;
            double t = (bx * (x2 - x1) + by * (y2 - y1)) / (length * length);
            if (t <= 0.05 || t >= 0.95) {
                continue;
            }
            double side = bx * nx + by * ny;          // відстань центру кружка від прямої (зі знаком)
            double need = bubbleRadius(b) + 10;
            double k = 2 * t * (1 - t);               // наскільки дуга відходить від прямої в цьому місці
            candidates.add((side - need) / k);
            candidates.add((side + need) / k);
        }
        candidates.sort((p, q) -> Double.compare(Math.abs(p), Math.abs(q)));
        for (double bend : candidates) {
            if (Math.abs(bend) <= length * 0.8 && clear(link, x1, y1, x2, y2, nx, ny, bend)) {
                return bend;
            }
        }
        return 0;
    }

    /** Чи не проходить дуга з таким вигином під жодним чужим кружком. */
    private boolean clear(Link link, double x1, double y1, double x2, double y2,
                          double nx, double ny, double bend) {
        double cx = (x1 + x2) / 2 + nx * bend;
        double cy = (y1 + y2) / 2 + ny * bend;
        for (int i = 1; i < 24; i++) {
            double t = i / 24.0;
            double px = (1 - t) * (1 - t) * x1 + 2 * t * (1 - t) * cx + t * t * x2;
            double py = (1 - t) * (1 - t) * y1 + 2 * t * (1 - t) * cy + t * t * y2;
            for (Bubble b : bubbles.values()) {
                if (b != link.a() && b != link.b()
                        && Math.hypot(b.x * scale + offsetX - px, b.y * scale + offsetY - py) < bubbleRadius(b) + 4) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Текст з обвідкою кольором фону, щоб читався поверх ліній. */
    private static void haloText(GraphicsContext g, String value, double x, double y, Color text, Color background) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (background != null) {
            g.setStroke(background);
            g.setLineWidth(3);
            g.strokeText(value, x, y);
        }
        g.setFill(text);
        g.fillText(value, x, y);
    }

    private void drawArrow(GraphicsContext g, int from, int to, Color color) {
        double x1 = screenX(from);
        double y1 = screenY(from);
        double x2 = screenX(to);
        double y2 = screenY(to);
        double angle = Math.atan2(y2 - y1, x2 - x1);
        // Стрілка закінчується на краю кружка, а не в центрі
        double tipX = x2 - Math.cos(angle) * (radius(to) + 2);
        double tipY = y2 - Math.sin(angle) * (radius(to) + 2);

        g.setStroke(color);
        g.setLineWidth(1.6);
        g.strokeLine(x1, y1, tipX, tipY);
        double size = 7;
        g.strokeLine(tipX, tipY, tipX - size * Math.cos(angle - 0.45), tipY - size * Math.sin(angle - 0.45));
        g.strokeLine(tipX, tipY, tipX - size * Math.cos(angle + 0.45), tipY - size * Math.sin(angle + 0.45));
    }

    private boolean inCommunity(int index) {
        return highlightedCommunity != null && highlightedCommunity.equals(nodes.get(index).community());
    }

    /** Розмір вузла росте з кількістю зв'язків і трохи — з масштабом. */
    private double radius(int index) {
        double zoom = Math.max(0.8, Math.min(2.0, Math.sqrt(scale / baseScale)));
        return (2 + Math.sqrt(degree[index]) * 0.55) * zoom;
    }

    private double screenX(int index) {
        return positions[index][0] * scale + offsetX;
    }

    private double screenY(int index) {
        return positions[index][1] * scale + offsetY;
    }

    private Color themeTextColor() {
        Paint paint = textProbe.getTextFill();
        return paint instanceof Color color ? color : Color.GRAY;
    }

    /** Колір фону полотна з поточної теми (null — фон не задано). */
    private Color themeBackground() {
        if (getBackground() == null || getBackground().getFills().isEmpty()) {
            return null;
        }
        Paint paint = getBackground().getFills().get(0).getFill();
        return paint instanceof Color color && color.getOpacity() > 0 ? color : null;
    }
}