package bms.player.beatoraja.tool;

import javafx.scene.Node;

/** Settings panel shown inside the launcher. Loaded only after the user selects the tool. */
public interface ToolPanelProvider {
    int API_VERSION = 1;

    /** Called on the JavaFX thread. Must return a non-null node. */
    Node createPanel(ToolPanelContext context);

    /** Called when the launcher saves its settings. */
    default void commit() {}

    /** Called once before the panel's class loader is closed. Never runs concurrently with {@link #commit()}. */
    default void dispose() {}
}
