package com.example.social.client.util;

import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import org.kordamp.ikonli.javafx.FontIcon;

/**
 * Власна рамка вікна замість системної: заголовок у стилі застосунку, кнопки «згорнути»,
 * «на весь екран» і «закрити», перетягування за заголовок і зміна розміру за краї вікна.
 *
 * <p>Головне вікно отримує всі три кнопки, модальні — лише «закрити». Ліворуч у заголовку
 * є місце ({@link #leading()}) для власних кнопок вікна, напр. «назад» у вікні поста.
 */
public final class WindowChrome {

    public enum Kind { MAIN, DIALOG }

    /** Висота смуги заголовка: додається до висоти сцени, щоб вміст лишився того ж розміру. */
    public static final double BAR_HEIGHT = 40;

    /** Ширина краю вікна, за який його можна тягнути, щоб змінити розмір. */
    private static final double EDGE = 5;
    private static final double MIN_WIDTH = 360;
    private static final double MIN_HEIGHT = 240;
    private static final double DEFAULT_WIDTH = 1100;
    private static final double DEFAULT_HEIGHT = 720;

    private static final String KEY = WindowChrome.class.getName();
    /** Розмір головного вікна до «на весь екран» — у властивостях вікна, бо рамка створюється заново з кожним екраном. */
    private static final String NORMAL_BOUNDS_KEY = KEY + ".normalBounds";

    private final Stage stage;
    private final Kind kind;
    private final HBox leading = new HBox(4);
    private final FontIcon maximizeIcon = new FontIcon("far-square");
    private Button maximizeButton;

    private double dragDx;
    private double dragDy;
    private double pressX;
    private double pressY;
    private boolean dragging;

    private Cursor resizeCursor;
    private double startX;
    private double startY;
    private double startWidth;
    private double startHeight;

    private WindowChrome(Stage stage, Kind kind) {
        this.stage = stage;
        this.kind = kind;
    }

    /** Прибрати системну рамку. Викликати до першого показу вікна. */
    public static void prepare(Stage stage) {
        if (!stage.isShowing() && stage.getStyle() != StageStyle.UNDECORATED) {
            stage.initStyle(StageStyle.UNDECORATED);
        }
    }

    /** Обгорнути вміст вікна рамкою з заголовком; результат — корінь сцени. */
    public static Parent wrap(Stage stage, Parent content, Kind kind) {
        prepare(stage);
        WindowChrome chrome = new WindowChrome(stage, kind);
        stage.getProperties().put(KEY, chrome);
        return chrome.build(content);
    }

    /** Рамка, яку вже встановлено у вікно (або null). */
    public static WindowChrome of(Stage stage) {
        return (WindowChrome) stage.getProperties().get(KEY);
    }

    /** Місце в заголовку ліворуч від назви — для кнопок конкретного вікна. */
    public HBox leading() {
        return leading;
    }

    private Parent build(Parent content) {
        Label title = new Label();
        title.textProperty().bind(stage.titleProperty());
        title.getStyleClass().add("window-title");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        leading.setAlignment(Pos.CENTER_LEFT);

        HBox bar = new HBox(6, leading, title, spacer);
        bar.getStyleClass().add("window-bar");
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setMinHeight(BAR_HEIGHT);
        bar.setPrefHeight(BAR_HEIGHT);
        bar.setMaxHeight(BAR_HEIGHT);

        if (kind == Kind.MAIN) {
            bar.getChildren().add(windowButton(new FontIcon("fas-minus"), "Згорнути", () -> stage.setIconified(true)));
            maximizeButton = windowButton(maximizeIcon, "На весь екран", this::toggleMaximize);
            bar.getChildren().add(maximizeButton);
            stage.widthProperty().addListener((obs, old, w) -> updateMaximizeIcon());
            stage.heightProperty().addListener((obs, old, h) -> updateMaximizeIcon());
            updateMaximizeIcon();
        }
        bar.getChildren().add(closeButton(stage::close));

        bar.setOnMousePressed(this::onBarPressed);
        bar.setOnMouseDragged(this::onBarDragged);
        bar.setOnMouseReleased(e -> dragging = false);
        bar.setOnMouseClicked(e -> {
            if (kind == Kind.MAIN && e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2 && !onButton(e)) {
                toggleMaximize();
            }
        });

        BorderPane frame = new BorderPane(content);
        frame.setTop(bar);
        frame.getStyleClass().add("window-frame");
        frame.sceneProperty().addListener((obs, old, scene) -> {
            if (scene != null) {
                installResize(scene);
            }
        });
        return frame;
    }

    // ---------- кнопки ----------

    /** Кнопка «закрити» у стилі застосунку (червоніє під курсором). */
    public static Button closeButton(Runnable action) {
        Button button = windowButton(new FontIcon("fas-times"), "Закрити", action);
        button.getStyleClass().add("window-button-close");
        return button;
    }

    /** Кнопка «назад» для заголовка вікна. */
    public static Button backButton(String tooltip, Runnable action) {
        Button button = windowButton(new FontIcon("fas-arrow-left"), tooltip, action);
        button.getStyleClass().add("window-button-back");
        return button;
    }

    private static Button windowButton(FontIcon icon, String tooltip, Runnable action) {
        icon.getStyleClass().add("window-button-icon");
        Button button = new Button();
        button.setGraphic(icon);
        button.getStyleClass().add("window-button");
        button.setFocusTraversable(false);
        button.setTooltip(new Tooltip(tooltip));
        button.setOnAction(e -> action.run());
        return button;
    }

    private static boolean onButton(MouseEvent e) {
        Node node = e.getPickResult().getIntersectedNode();
        while (node != null) {
            if (node instanceof Button) {
                return true;
            }
            node = node.getParent();
        }
        return false;
    }

    // ---------- перетягування і «на весь екран» ----------

    private void onBarPressed(MouseEvent e) {
        dragging = e.getButton() == MouseButton.PRIMARY && !onButton(e) && !stage.isFullScreen();
        pressX = e.getScreenX();
        pressY = e.getScreenY();
        dragDx = e.getScreenX() - stage.getX();
        dragDy = e.getScreenY() - stage.getY();
    }

    private void onBarDragged(MouseEvent e) {
        if (!dragging) {
            return;
        }
        if (kind == Kind.MAIN && isFilled()) {
            // вікно на весь екран «відривається» від країв лише після помітного руху
            if (Math.hypot(e.getScreenX() - pressX, e.getScreenY() - pressY) < 6) {
                return;
            }
            double ratio = dragDx / stage.getWidth();
            Rectangle2D normal = normalBounds();
            stage.setWidth(normal.getWidth());
            stage.setHeight(normal.getHeight());
            dragDx = normal.getWidth() * ratio;   // курсор лишається на тому ж місці заголовка
        }
        stage.setX(e.getScreenX() - dragDx);
        stage.setY(e.getScreenY() - dragDy);
    }

    private boolean isFilled() {
        return SceneUtil.fillsScreen(stage);
    }

    private void toggleMaximize() {
        if (isFilled()) {
            Rectangle2D normal = normalBounds();
            stage.setX(normal.getMinX());
            stage.setY(normal.getMinY());
            stage.setWidth(normal.getWidth());
            stage.setHeight(normal.getHeight());
        } else {
            stage.getProperties().put(NORMAL_BOUNDS_KEY,
                    new Rectangle2D(stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight()));
            SceneUtil.fillScreen(stage, SceneUtil.screenOf(stage));
        }
        updateMaximizeIcon();
    }

    /** Розмір «звичайного» вікна: попередній або 1100×720 посередині екрана. */
    private Rectangle2D normalBounds() {
        if (stage.getProperties().get(NORMAL_BOUNDS_KEY) instanceof Rectangle2D saved
                && saved.getWidth() < stage.getWidth() - 1) {
            return saved;
        }
        Rectangle2D area = SceneUtil.screenOf(stage).getVisualBounds();
        double w = Math.min(DEFAULT_WIDTH, area.getWidth() - 80);
        double h = Math.min(DEFAULT_HEIGHT, area.getHeight() - 80);
        return new Rectangle2D(area.getMinX() + (area.getWidth() - w) / 2,
                area.getMinY() + (area.getHeight() - h) / 2, w, h);
    }

    private void updateMaximizeIcon() {
        if (maximizeButton == null) {
            return;
        }
        boolean filled = isFilled();
        maximizeIcon.setIconLiteral(filled ? "far-clone" : "far-square");
        maximizeButton.getTooltip().setText(filled ? "Зменшити вікно" : "На весь екран");
    }

    // ---------- зміна розміру за краї ----------

    private void installResize(Scene scene) {
        scene.addEventFilter(MouseEvent.MOUSE_MOVED, e -> scene.setCursor(edgeCursor(e, scene)));
        scene.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
            resizeCursor = e.getButton() == MouseButton.PRIMARY ? edgeCursor(e, scene) : null;
            if (resizeCursor != null) {
                pressX = e.getScreenX();
                pressY = e.getScreenY();
                startX = stage.getX();
                startY = stage.getY();
                startWidth = stage.getWidth();
                startHeight = stage.getHeight();
                e.consume();
            }
        });
        scene.addEventFilter(MouseEvent.MOUSE_DRAGGED, e -> {
            if (resizeCursor != null) {
                resize(e);
                e.consume();
            }
        });
        scene.addEventFilter(MouseEvent.MOUSE_RELEASED, e -> {
            if (resizeCursor != null) {
                resizeCursor = null;
                e.consume();
            }
        });
    }

    /** Курсор зміни розміру, якщо миша біля краю вікна; null — звичайні курсори елементів. */
    private Cursor edgeCursor(MouseEvent e, Scene scene) {
        if (!stage.isResizable() || stage.isFullScreen() || (kind == Kind.MAIN && isFilled())) {
            return null;
        }
        boolean left = e.getSceneX() < EDGE;
        boolean right = e.getSceneX() > scene.getWidth() - EDGE;
        boolean top = e.getSceneY() < EDGE;
        boolean bottom = e.getSceneY() > scene.getHeight() - EDGE;
        if (top && left) return Cursor.NW_RESIZE;
        if (top && right) return Cursor.NE_RESIZE;
        if (bottom && left) return Cursor.SW_RESIZE;
        if (bottom && right) return Cursor.SE_RESIZE;
        if (left) return Cursor.W_RESIZE;
        if (right) return Cursor.E_RESIZE;
        if (top) return Cursor.N_RESIZE;
        if (bottom) return Cursor.S_RESIZE;
        return null;
    }

    private void resize(MouseEvent e) {
        double dx = e.getScreenX() - pressX;
        double dy = e.getScreenY() - pressY;
        double minWidth = Math.max(stage.getMinWidth(), MIN_WIDTH);
        double minHeight = Math.max(stage.getMinHeight(), MIN_HEIGHT);
        Cursor c = resizeCursor;

        if (c == Cursor.E_RESIZE || c == Cursor.NE_RESIZE || c == Cursor.SE_RESIZE) {
            stage.setWidth(Math.max(minWidth, startWidth + dx));
        }
        if (c == Cursor.W_RESIZE || c == Cursor.NW_RESIZE || c == Cursor.SW_RESIZE) {
            double width = Math.max(minWidth, startWidth - dx);
            stage.setX(startX + startWidth - width);
            stage.setWidth(width);
        }
        if (c == Cursor.S_RESIZE || c == Cursor.SE_RESIZE || c == Cursor.SW_RESIZE) {
            stage.setHeight(Math.max(minHeight, startHeight + dy));
        }
        if (c == Cursor.N_RESIZE || c == Cursor.NW_RESIZE || c == Cursor.NE_RESIZE) {
            double height = Math.max(minHeight, startHeight - dy);
            stage.setY(startY + startHeight - height);
            stage.setHeight(height);
        }
    }

    // ---------- вікна підтвердження (Alert) ----------

    /**
     * Оформити стандартне вікно підтвердження так само, як інші вікна: без системної рамки,
     * із заголовком застосунку, кнопкою «закрити» і українськими кнопками «Так» / «Скасувати».
     * Викликати до showAndWait().
     */
    public static void style(Dialog<?> dialog) {
        dialog.initStyle(StageStyle.UNDECORATED);
        DialogPane pane = dialog.getDialogPane();
        // кольори теми задано на корені сцени (.root), тож тему ставимо на всю сцену вікна
        if (pane.getScene() != null) {
            ThemeManager.getInstance().applyTo(pane.getScene());
        }
        pane.sceneProperty().addListener((obs, old, scene) -> {
            if (scene != null) {
                ThemeManager.getInstance().applyTo(scene);
            }
        });
        pane.getStyleClass().add("app-dialog");
        dialog.setGraphic(null);

        boolean confirmation = dialog instanceof Alert alert && alert.getAlertType() == Alert.AlertType.CONFIRMATION;
        Label title = new Label(confirmation ? "Підтвердження" : dialog.getTitle());
        title.getStyleClass().add("window-title");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        // close() без результату завершує вікно кнопкою «Скасувати» — як системний хрестик
        HBox header = new HBox(6, title, spacer, closeButton(dialog::close));
        header.getStyleClass().add("window-bar");
        header.setAlignment(Pos.CENTER_LEFT);
        header.setMinHeight(BAR_HEIGHT);

        double[] offset = new double[2];
        header.setOnMousePressed(e -> {
            offset[0] = e.getScreenX() - dialog.getX();
            offset[1] = e.getScreenY() - dialog.getY();
        });
        header.setOnMouseDragged(e -> {
            if (!onButton(e)) {
                dialog.setX(e.getScreenX() - offset[0]);
                dialog.setY(e.getScreenY() - offset[1]);
            }
        });
        pane.setHeader(header);

        if (pane.lookupButton(ButtonType.OK) instanceof Button ok) {
            ok.setText("Так");
            ok.getStyleClass().add("button-primary");
        }
        if (pane.lookupButton(ButtonType.CANCEL) instanceof Button cancel) {
            cancel.setText("Скасувати");
            cancel.getStyleClass().add("button-secondary");
        }
    }
}