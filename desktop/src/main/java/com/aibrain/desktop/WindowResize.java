package com.aibrain.desktop;

import javafx.scene.Cursor;
import javafx.scene.Parent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;

/**
 * Resize from the window's own edges. JavaFX 17 runs through XWayland on GNOME, where the frame
 * leaves only a few pixels to grab. {@link #wrap} lays a transparent layer over the content with an
 * {@link #EDGE}-pixel grip on every side and a {@link #CORNER}-pixel one in every corner, each with its resize cursor. Only the grips take
 * the mouse (the layer itself does not pick), so the content behaves as before.
 */
final class WindowResize {

    static final int EDGE = 8;
    /** Corners are larger: they are the usual place to grab. */
    static final int CORNER = 16;

    // Bits of the edges a grip moves.
    static final int W = 1, E = 2, N = 4, S = 8;

    static Cursor cursor(int e) {
        return switch (e) {
            case W -> Cursor.W_RESIZE;
            case E -> Cursor.E_RESIZE;
            case N -> Cursor.N_RESIZE;
            case S -> Cursor.S_RESIZE;
            case N | W -> Cursor.NW_RESIZE;
            case N | E -> Cursor.NE_RESIZE;
            case S | W -> Cursor.SW_RESIZE;
            case S | E -> Cursor.SE_RESIZE;
            default -> Cursor.DEFAULT;
        };
    }

    /**
     * The new bounds {x, y, width, height} after dragging edges {@code e} by (dx, dy) from the
     * start bounds; the opposite edge stays put and the size never goes below the minimum.
     */
    static double[] resize(int e, double x, double y, double w, double h,
                           double dx, double dy, double minW, double minH) {
        double nx = x, ny = y, nw = w, nh = h;
        if ((e & E) != 0) nw = Math.max(minW, w + dx);
        if ((e & S) != 0) nh = Math.max(minH, h + dy);
        if ((e & W) != 0) { nw = Math.max(minW, w - dx); nx = x + w - nw; }
        if ((e & N) != 0) { nh = Math.max(minH, h - dy); ny = y + h - nh; }
        return new double[]{nx, ny, nw, nh};
    }

    /** The scene root: the content with the grips on top. */
    static Parent wrap(Stage stage, Parent content) {
        Pane layer = new Pane() {
            @Override protected void layoutChildren() {
                double w = getWidth(), h = getHeight();
                for (var n : getChildren()) {
                    int e = (int) n.getUserData();
                    boolean corner = Integer.bitCount(e) == 2;
                    double gw = corner ? CORNER : (e & (W | E)) != 0 ? EDGE : w - 2 * EDGE;
                    double gh = corner ? CORNER : (e & (N | S)) != 0 ? EDGE : h - 2 * EDGE;
                    double x = (e & W) != 0 ? 0 : (e & E) != 0 ? w - gw : EDGE;
                    double y = (e & N) != 0 ? 0 : (e & S) != 0 ? h - gh : EDGE;
                    n.resizeRelocate(x, y, Math.max(0, gw), Math.max(0, gh));
                }
            }
        };
        layer.setPickOnBounds(false);
        // Corners last: they lie over the ends of the edge grips.
        for (int e : new int[]{W, E, N, S, N | W, N | E, S | W, S | E}) layer.getChildren().add(grip(stage, e));
        // Maximized or full screen: nothing to resize, the content gets the edges back.
        layer.visibleProperty().bind(stage.maximizedProperty().or(stage.fullScreenProperty()).not());
        return new StackPane(content, layer);
    }

    private static Region grip(Stage stage, int e) {
        Region g = new Region();
        g.setUserData(e);
        g.setCursor(cursor(e));
        g.setManaged(false);
        double[] start = new double[6];   // x, y, w, h, screenX, screenY
        g.setOnMousePressed(m -> {
            start[0] = stage.getX(); start[1] = stage.getY();
            start[2] = stage.getWidth(); start[3] = stage.getHeight();
            start[4] = m.getScreenX(); start[5] = m.getScreenY();
            m.consume();
        });
        g.setOnMouseDragged(m -> {
            if (!m.isPrimaryButtonDown()) return;
            double[] b = resize(e, start[0], start[1], start[2], start[3],
                m.getScreenX() - start[4], m.getScreenY() - start[5],
                Math.max(stage.getMinWidth(), 200), Math.max(stage.getMinHeight(), 150));
            if ((e & (W | N)) != 0) { stage.setX(b[0]); stage.setY(b[1]); }
            stage.setWidth(b[2]);
            stage.setHeight(b[3]);
            m.consume();
        });
        g.addEventHandler(MouseEvent.MOUSE_CLICKED, MouseEvent::consume);
        return g;
    }

    private WindowResize() {}
}
