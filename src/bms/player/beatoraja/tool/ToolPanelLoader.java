package bms.player.beatoraja.tool;

import bms.player.beatoraja.tool.ToolRegistry.*;
import javafx.scene.Node;

import java.io.IOException;
import java.lang.reflect.*;
import java.net.*;
import java.util.Objects;
import java.util.logging.Logger;

/** Loads an embedded panel only on explicit selection. Closing releases the panel JARs. */
public final class ToolPanelLoader {
    private ToolPanelLoader() {}

    public static final class MountedPanel implements AutoCloseable {
        private final Tool tool;
        private final ToolPanelProvider provider;
        private final Node node;
        private final URLClassLoader classLoader;
        private boolean closed;
        private boolean committing;
        private boolean closePending;

        private MountedPanel(Tool tool, ToolPanelProvider provider, Node node, URLClassLoader classLoader) {
            this.tool = tool;
            this.provider = provider;
            this.node = node;
            this.classLoader = classLoader;
        }

        public Tool tool() { return tool; }
        public Node node() { return node; }

        /** Serialized with {@link #close()}: the provider is never disposed while it is committing. */
        public synchronized void commit() throws IOException {
            if (closed) throw new IOException("Panel closed: "+tool.id());
            committing = true;
            try {
                run(classLoader,provider::commit);
            } catch (Throwable ex) {
                throw failure(tool,ex);
            } finally {
                committing = false;
                if (closePending) {
                    closePending = false;
                    close();
                }
            }
        }

        /** Waits for a running {@link #commit()}, then disposes the provider and closes its class loader once. */
        @Override public synchronized void close() {
            if (closed) return;
            if (committing) {
                closePending = true;
                return;
            }
            closed = true;
            release(tool,provider,classLoader);
        }
    }

    public static MountedPanel mount(Tool tool, ToolPanelContext context) throws IOException {
        Objects.requireNonNull(context);
        PanelSpec spec = tool.panel().orElseThrow(() -> new IOException("No panel: "+tool.id()));
        if (!spec.supportsApi(ToolPanelProvider.API_VERSION))
            throw new IOException("Unsupported panel API: "+tool.id());
        URL[] urls = new URL[spec.classpath().size()];
        // The JARs may have changed since discovery.
        for (int i=0; i<urls.length; i++)
            urls[i] = ToolRegistry.checkPanelJar(tool.directory(),spec.classpath().get(i)).toUri().toURL();
        // Parent first: the SPI and JavaFX always come from the host.
        URLClassLoader loader = new URLClassLoader("tool-panel-"+tool.id(),urls,ToolPanelProvider.class.getClassLoader());
        ToolPanelProvider provider = null;
        try {
            Class<?> type = Class.forName(spec.className(),false,loader);
            if (!ToolPanelProvider.class.isAssignableFrom(type) || Modifier.isAbstract(type.getModifiers()))
                throw new IOException("Not a panel provider: "+spec.className());
            Constructor<?> constructor = type.getConstructor();
            ToolPanelProvider created = (ToolPanelProvider) call(loader,() -> constructor.newInstance());
            provider = created;
            Node node = call(loader,() -> created.createPanel(context));
            if (node==null) throw new IOException("Panel returned no node: "+tool.id());
            return new MountedPanel(tool,provider,node,loader);
        } catch (Throwable ex) {
            release(tool,provider,loader);
            throw failure(tool,ex);
        }
    }

    private interface Call<T> { T run() throws Exception; }

    private static <T> T call(ClassLoader loader, Call<T> action) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            return action.run();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private static void run(ClassLoader loader, Runnable action) throws Exception {
        call(loader,() -> { action.run(); return null; });
    }

    private static void release(Tool tool, ToolPanelProvider provider, URLClassLoader loader) {
        if (provider!=null) {
            try {
                run(loader,provider::dispose);
            } catch (Throwable ex) {
                if (ex instanceof VirtualMachineError error) throw error;
                Logger.getGlobal().warning(tool.id()+" panel dispose: "+ex);
            }
        }
        try {
            loader.close();
        } catch (IOException ex) {
            Logger.getGlobal().warning(tool.id()+" panel close: "+ex.getMessage());
        }
    }

    private static IOException failure(Tool tool, Throwable ex) {
        if (ex instanceof VirtualMachineError error) throw error;
        if (ex instanceof InvocationTargetException wrapped && wrapped.getCause()!=null) ex = wrapped.getCause();
        if (ex instanceof IOException io) return io;
        return new IOException(tool.id()+" panel: "+ex,ex);
    }
}
