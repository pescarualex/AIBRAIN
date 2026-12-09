package com.aibrain.desktop;

import javafx.scene.Cursor;
import org.junit.jupiter.api.Test;

import static com.aibrain.desktop.WindowResize.*;
import static org.junit.jupiter.api.Assertions.*;

/** The edge grips: which cursor each shows and how dragging it changes the window bounds. */
class WindowResizeTest {

    @Test
    void everyGripHasItsResizeCursor() {
        assertEquals(Cursor.E_RESIZE, cursor(E));
        assertEquals(Cursor.NW_RESIZE, cursor(N | W));
        assertEquals(Cursor.SE_RESIZE, cursor(S | E));
        assertEquals(Cursor.SW_RESIZE, cursor(S | W));
    }

    @Test
    void eastAndSouthGrowFromTheTopLeft() {
        assertArrayEquals(new double[]{100, 50, 1030, 840}, resize(S | E, 100, 50, 1000, 800, 30, 40, 780, 500));
    }

    @Test
    void westAndNorthKeepTheOppositeEdge() {
        double[] b = resize(N | W, 100, 50, 1000, 800, -20, 10, 780, 500);
        assertArrayEquals(new double[]{80, 60, 1020, 790}, b);
        assertEquals(1100, b[0] + b[2]);   // right edge unchanged
        assertEquals(850, b[1] + b[3]);    // bottom edge unchanged
    }

    @Test
    void neverBelowTheMinimum() {
        assertArrayEquals(new double[]{320, 50, 780, 800}, resize(W, 100, 50, 1000, 800, 900, 0, 780, 500));
        assertArrayEquals(new double[]{100, 50, 1000, 500}, resize(S, 100, 50, 1000, 800, 0, -900, 780, 500));
    }
}
