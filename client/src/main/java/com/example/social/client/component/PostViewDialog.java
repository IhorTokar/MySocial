package com.example.social.client.component;

import com.example.social.client.service.ApiClient;
import com.example.social.client.service.PostApiService;
import com.example.social.client.util.SceneUtil;
import com.example.social.client.util.WindowChrome;
import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.KeyCode;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Один пост в окремому вікні (клік по картці або сповіщення): та сама картка, що й у стрічці,
 * а під нею — «Схожі за змістом» (найближчі за вектором тексту).
 *
 * <p>Вікно поста завжди одне: якщо воно вже відкрите (напр., клік по схожому посту), у ньому
 * просто показується інший пост, а кнопка «назад» у заголовку (або Alt+←) повертає до попереднього.
 * Зі схожих видно один, решта — за кнопкою «Ще». Коментарі, як і в стрічці, відкриваються кнопкою.
 * Esc закриває вікно.
 */
public final class PostViewDialog {

    private static final int SIMILAR = 5;
    private static final int SNIPPET = 110;

    /** Єдине відкрите вікно поста (null — закрите). */
    private static PostViewDialog open;

    private final Stage stage = new Stage();
    private final ListView<PostApiService.PostItem> list = new ListView<>();
    private final ScrollPane scroll;
    private final Button backButton = WindowChrome.backButton("Назад до попереднього поста (Alt+←)", this::goBack);
    private final Label similarHeader = new Label("Схожі за змістом");
    private final Button moreButton = new Button();
    private final VBox firstSimilar = new VBox();
    private final VBox moreSimilar = new VBox(6);
    private final VBox similarSection;

    /** Пости, з яких перейшли до поточного через «Схожі за змістом» (останній — зверху). */
    private final Deque<PostApiService.PostItem> history = new ArrayDeque<>();

    private Consumer<Long> onOpenProfile = id -> { };
    private Consumer<PostApiService.PostItem> onChanged = p -> { };
    /** Номер завантаження схожих: відповідь для попереднього поста ігнорується. */
    private int similarRequest;
    /** Іде заміна поста у вікні — це не зміна, про яку треба повідомляти стрічку. */
    private boolean replacing;

    private PostViewDialog(Window owner) {
        list.getStyleClass().add("list-view");
        list.setCellFactory(l -> {
            PostListCell cell = new PostListCell(userId -> {
                stage.close();
                onOpenProfile.accept(userId);
            }).inDialog();
            // список завжди заввишки з картку: схожі пости йдуть одразу під нею, без порожнього місця
            cell.heightProperty().addListener((obs, old, h) -> fitListTo(cell));
            return cell;
        });
        list.getItems().addListener((ListChangeListener<PostApiService.PostItem>) change -> {
            while (change.next()) {
                if (!replacing && (change.wasReplaced() || change.wasAdded())) {
                    change.getAddedSubList().forEach(p -> onChanged.accept(p));
                }
            }
        });

        similarHeader.getStyleClass().add("post-title");
        moreButton.getStyleClass().addAll("button", "button-secondary");
        moreButton.setOnAction(e -> toggleMore());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = new HBox(10, similarHeader, spacer, moreButton);
        header.setAlignment(Pos.CENTER_LEFT);

        similarSection = new VBox(6, header, firstSimilar, moreSimilar);
        similarSection.setPadding(new Insets(4, 16, 12, 16));
        setShown(similarSection, false);
        setShown(moreSimilar, false);

        // пост із розгорнутими коментарями може бути вищим за вікно — тоді гортається все вікно
        scroll = new ScrollPane(new VBox(list, similarSection));
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("edge-to-edge");
        // список сам не гортається (він заввишки з картку), тож коліщатко над постом гортає все вікно
        list.addEventFilter(ScrollEvent.SCROLL, this::scrollWindow);

        stage.initOwner(owner);
        stage.initModality(Modality.WINDOW_MODAL);
        stage.setScene(SceneUtil.createDialog(stage, scroll, 760, 720));
        WindowChrome.of(stage).leading().getChildren().add(backButton);
        setShown(backButton, false);

        stage.getScene().setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                stage.close();
            } else if (e.getCode() == KeyCode.LEFT && e.isAltDown()) {
                goBack();
            }
        });
        stage.setOnHidden(e -> {
            if (open == this) {
                open = null;
            }
        });
    }

    public static void show(Window owner, PostApiService.PostItem post, Consumer<Long> onOpenProfile) {
        show(owner, post, onOpenProfile, updated -> { });
    }

    /**
     * @param onOpenProfile клік по автору — вікно закривається й відкривається профіль
     * @param onChanged     лайк, збереження чи новий коментар у вікні — щоб оновити картку в стрічці
     */
    public static void show(Window owner, PostApiService.PostItem post,
                            Consumer<Long> onOpenProfile, Consumer<PostApiService.PostItem> onChanged) {
        if (open == null) {
            open = new PostViewDialog(owner);
        }
        open.history.clear();   // пост відкрито зі стрічки — «назад» починається з нього
        open.display(post, onOpenProfile, onChanged);
    }

    /** Показати пост у цьому вікні (нове вікно не відкривається). */
    private void display(PostApiService.PostItem post, Consumer<Long> onOpenProfile,
                         Consumer<PostApiService.PostItem> onChanged) {
        this.onOpenProfile = onOpenProfile;
        this.onChanged = onChanged;
        replacing = true;
        list.getItems().setAll(post);
        replacing = false;
        list.scrollTo(0);
        scroll.setVvalue(0);
        stage.setTitle("Пост @" + post.authorUsername());
        setShown(backButton, !history.isEmpty());

        firstSimilar.getChildren().clear();
        moreSimilar.getChildren().clear();
        setShown(similarSection, false);
        setShown(moreSimilar, false);
        loadSimilar(post.postId());

        if (stage.isShowing()) {
            stage.toFront();
        } else {
            stage.show();
        }
    }

    /** Перейти до схожого поста, запам'ятавши поточний для «назад». */
    private void openSimilar(PostApiService.PostItem post) {
        if (!list.getItems().isEmpty()) {
            history.push(list.getItems().get(0));   // з актуальними лайками й коментарями
        }
        display(post, onOpenProfile, onChanged);
    }

    private void goBack() {
        if (!history.isEmpty()) {
            display(history.pop(), onOpenProfile, onChanged);
        }
    }

    private void scrollWindow(ScrollEvent e) {
        double hidden = scroll.getContent().getBoundsInLocal().getHeight() - scroll.getViewportBounds().getHeight();
        if (hidden > 0) {
            scroll.setVvalue(Math.clamp(scroll.getVvalue() - e.getDeltaY() / hidden, 0, 1));
        }
        e.consume();
    }

    private void fitListTo(PostListCell cell) {
        if (cell.isEmpty() || cell.getHeight() <= 0) {
            return;
        }
        double height = cell.getHeight() + list.snappedTopInset() + list.snappedBottomInset() + 2;
        list.setMinHeight(height);
        list.setPrefHeight(height);
        list.setMaxHeight(height);
    }

    private void loadSimilar(Long postId) {
        int request = ++similarRequest;
        Thread.ofVirtual().start(() -> {
            try {
                PostApiService.FeedResult result = new PostApiService(new ApiClient()).getSimilarPosts(postId, SIMILAR);
                if (!result.success() || result.posts().isEmpty()) {
                    return;
                }
                Platform.runLater(() -> {
                    if (request == similarRequest) {
                        showSimilar(result.posts());
                    }
                });
            } catch (Exception ignored) {
                // схожі пости — додаткова інформація; без них вікно поста працює як і раніше
            }
        });
    }

    /** Перший схожий видно одразу, решта — під кнопкою «Ще». */
    private void showSimilar(List<PostApiService.PostItem> posts) {
        firstSimilar.getChildren().setAll(row(posts.get(0)));
        for (PostApiService.PostItem p : posts.subList(1, posts.size())) {
            moreSimilar.getChildren().add(row(p));
        }
        int rest = posts.size() - 1;
        moreButton.setText("Ще " + rest);
        setShown(moreButton, rest > 0);
        setShown(moreSimilar, false);
        setShown(similarSection, true);
    }

    private void toggleMore() {
        boolean expand = !moreSimilar.isVisible();
        setShown(moreSimilar, expand);
        moreButton.setText(expand ? "Згорнути" : "Ще " + moreSimilar.getChildren().size());
    }

    /** Рядок: автор, схожість і початок тексту; клік показує той пост у цьому ж вікні. */
    private VBox row(PostApiService.PostItem p) {
        String score = p.matchScore() == null ? "" : String.format(Locale.ROOT, " · схожість %.0f%%", p.matchScore() * 100);
        String tags = p.tags().isEmpty() ? "" : " · #" + String.join(" #", p.tags());
        Label meta = new Label(p.authorNameOrUsername() + " @" + p.authorUsername() + score + tags);
        meta.getStyleClass().add("post-handle");
        String text = p.text() == null ? "" : p.text().replace('\n', ' ');
        Label snippet = new Label(text.length() > SNIPPET ? text.substring(0, SNIPPET) + "…" : text);
        snippet.getStyleClass().add("post-text");
        VBox row = new VBox(2, meta, snippet);
        row.getStyleClass().add("similar-row");
        row.setOnMouseClicked(e -> openSimilar(p));
        return row;
    }

    private static void setShown(javafx.scene.Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
    }
}