package com.example.social.client;

import com.example.social.client.util.SceneUtil;
import javafx.application.Application;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.stage.Stage;

public class ClientApplication extends Application {

    @Override
    public void start(Stage stage) throws Exception {
        SceneUtil.initMainWindow(stage);   // власна рамка вікна замість системної
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/login.fxml"));
        Parent root = loader.load();

        stage.setTitle(com.example.social.client.util.AppConfig.name());
        SceneUtil.switchScene(stage, root, 400, 400);
        SceneUtil.setUpMainWindow(stage);
        stage.show();
    }

    @Override
    public void stop() {
        com.example.social.client.service.ChatConnection.getInstance().disconnect();
    }

    public static void main(String[] args) {
        launch(args);
    }
}