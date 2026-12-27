package bms.player.beatoraja.tool;

import java.nio.file.Path;
import java.util.Locale;

/** Host services available to an embedded tool panel. Status methods may be called from any thread. */
public interface ToolPanelContext {
    String toolId();
    Path toolDirectory();
    Path gameRoot();
    Locale locale();
    void reportStatus(String message);
    default void setBusy(boolean busy) {}
}
