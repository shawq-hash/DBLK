package org.example;

import javafx.application.Application;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import org.w3c.dom.Node;

import java.io.IOException;

public class App extends Application {

    public static final String APP_VERSION = "1.0.2";
    public static final String GITHUB_OWNER = "shawq-hash";
    public static final String GITHUB_REPO  = "DBLK";

    private double dragOffsetX, dragOffsetY;
    private static Scene scene;

    @Override
    public void start(Stage stage) throws IOException {

        // ✅ Auto-update check (silent) - runs in background
        AutoUpdater.startAutoUpdateCheck(GITHUB_OWNER, GITHUB_REPO, APP_VERSION);

        FXMLLoader loader = new FXMLLoader(getClass().getResource("/dblk.fxml"));
        Parent root = loader.load();
        root.getStyleClass().add("app-root");


        DblkController controller = loader.getController();
        controller.setStage(stage);

        scene = new Scene(root, 600, 620);

        var cssUrl = getClass().getResource("/dblk.css");
        System.out.println("CSS URL = " + cssUrl);

        if (cssUrl != null) {
            scene.getStylesheets().add(cssUrl.toExternalForm());
            System.out.println("Stylesheets loaded = " + scene.getStylesheets());
        } else {
            System.out.println("❌ dblk.css NOT found on classpath!");
        }

        scene.setOnMousePressed(event -> {
            dragOffsetX = event.getScreenX() - stage.getX();
            dragOffsetY = event.getScreenY() - stage.getY();
        });

        scene.setOnMouseDragged(event -> {
            stage.setX(event.getScreenX() - dragOffsetX);
            stage.setY(event.getScreenY() - dragOffsetY);
        });

        stage.initStyle(StageStyle.UNDECORATED);
        stage.setScene(scene);
        stage.show();
    }

    public static void main(String[] args) {
        launch();
    }
}
