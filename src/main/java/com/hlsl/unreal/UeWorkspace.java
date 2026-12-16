package com.hlsl.unreal;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.FileEditorManagerListener;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.psi.PsiFile;
import com.intellij.util.Alarm;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/** Only immutable, already published results are read on IDE completion and navigation threads. */
@Service(Service.Level.PROJECT)
public final class UeWorkspace implements Disposable {
    private static final Logger LOG = Logger.getInstance(UeWorkspace.class);
    private final Project project;
    private final ExecutorService worker = AppExecutorUtil.createBoundedApplicationPoolExecutor("Hydrogen shaders", 1);
    private final Alarm debounce = new Alarm(Alarm.ThreadToUse.POOLED_THREAD, this);
    private final Map<Path, UeContext> contexts = new LinkedHashMap<>(16, .75f, true);
    private final Map<Path, Integer> pending = new LinkedHashMap<>();
    // Only one import question can be active per editor. This map is bounded by the open-file cache.
    private final Map<Path, Consumer<UeContext>> pendingHints = new HashMap<>();
    private final Map<Path, Runnable> pendingPopups = new HashMap<>();
    private final Set<Path> dirty = new HashSet<>();
    private final Map<Path, Integer> editors = new LinkedHashMap<>(16, .75f, true);
    private volatile boolean disposed;
    private volatile Set<Path> watched = Set.of();
    private boolean running;
    private boolean reload;
    private UeIndex index; // Worker only.

    public UeWorkspace(Project project) {
        this.project = project;
        project.getMessageBus().connect(this).subscribe(VirtualFileManager.VFS_CHANGES, new BulkFileListener() {
            @Override public void after(@NotNull List<? extends VFileEvent> events) {
                for (VFileEvent event : events) {
                    String path = event.getPath();
                    if (event.getFileSystem() instanceof com.intellij.openapi.vfs.LocalFileSystem && relevant(path)) {
                        changed(Path.of(path));
                    }
                }
            }
        });
        EditorFactory.getInstance().getEventMulticaster().addDocumentListener(new DocumentListener() {
            @Override public void documentChanged(@NotNull DocumentEvent event) {
                VirtualFile file = FileDocumentManager.getInstance().getFile(event.getDocument());
                if (file != null && file.isInLocalFileSystem() && relevant(file.getPath())) changed(file.toNioPath());
            }
        }, this);
    }

    public static final class OpenListener implements FileEditorManagerListener {
        @Override public void fileOpened(@NotNull FileEditorManager manager, @NotNull VirtualFile file) {
            if (isShader(file) && file.isInLocalFileSystem()) {
                manager.getProject().getService(UeWorkspace.class).get(file.toNioPath(), Integer.MAX_VALUE);
            }
        }

        @Override public void fileClosed(@NotNull FileEditorManager manager, @NotNull VirtualFile file) {
            if (isShader(file) && file.isInLocalFileSystem()) {
                var workspace = manager.getProject().getServiceIfCreated(UeWorkspace.class);
                if (workspace != null) workspace.closed(file.toNioPath());
            }
        }
    }

    synchronized void closed(Path path) {
        editors.remove(path);
        contexts.remove(path);
        pending.remove(path);
        pendingHints.remove(path);
        pendingPopups.remove(path);
    }

    public static boolean isShader(VirtualFile file) {
        return file != null && ("usf".equalsIgnoreCase(file.getExtension()) || "ush".equalsIgnoreCase(file.getExtension()));
    }

    public static boolean accepts(PsiFile file) {
        return file != null && isShader(file.getOriginalFile().getVirtualFile());
    }

    public static UeContext context(PsiFile file, int offset) {
        VirtualFile vf = file.getOriginalFile().getVirtualFile();
        if (vf == null || !vf.isInLocalFileSystem()) return UeContext.empty("Not a local shader.");
        return file.getProject().getService(UeWorkspace.class).get(vf.toNioPath(), offset);
    }

    /** Include targets do not depend on the caret's declaration scope. */
    public static UeContext forInclude(PsiFile file) {
        VirtualFile vf = file.getOriginalFile().getVirtualFile();
        if (vf == null || !vf.isInLocalFileSystem()) return UeContext.empty("Not a local shader.");
        var service = file.getProject().getService(UeWorkspace.class);
        synchronized (service) {
            UeContext cached = service.contexts.get(vf.toNioPath());
            return cached == null ? service.get(vf.toNioPath(), Integer.MAX_VALUE) : cached;
        }
    }

    synchronized List<UeMetadata.Target> defaultsAt(Path file, String name, int start) {
        return contexts.values().stream().flatMap(ctx -> ctx.defaultsAt(file, name, start).stream()).distinct().toList();
    }

    private static boolean relevant(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ush") || lower.endsWith(".usf") || lower.endsWith(".hlsl")
                || lower.endsWith(".hlsli") || lower.endsWith(".cpp") || lower.endsWith(".h")
                || lower.endsWith(".inl") || lower.endsWith(".vcxproj");
    }

    private synchronized void changed(Path file) {
        if (disposed) return;
        if (!watched.isEmpty() && !editors.containsKey(file) && watched.stream().noneMatch(file::startsWith)) return;
        if (editors.isEmpty()) {
            reload = true;
            return;
        }
        dirty.add(file);
        debounce.cancelAllRequests();
        debounce.addRequest(() -> refresh(false), 600);
    }

    synchronized void refresh(boolean reset) {
        if (disposed) return;
        reload |= reset;
        if (reset) {
            contexts.clear();
            watched = Set.of();
        }
        // Editors are in access order. Refresh the active document before other open tabs.
        var recent = new ArrayList<>(editors.keySet());
        Collections.reverse(recent);
        for (Path path : recent) pending.put(path, editors.get(path));
        start();
    }

    synchronized UeContext get(Path file, int offset) {
        editors.put(file, offset);
        if (editors.size() > 8) {
            Path oldest = editors.keySet().iterator().next();
            closed(oldest);
        }
        UeContext context = contexts.get(file);
        if (context != null && offset >= context.low && offset <= context.high) return context;
        pending.put(file, offset);
        start();
        return UeContext.empty(UeContext.INDEXING);
    }

    synchronized void afterIndex(Path file, int offset, Runnable request) {
        if (get(file, offset).indexing()) pendingPopups.put(file, request);
        else {
            pendingPopups.remove(file);
            request.run();
        }
    }

    synchronized void checkImport(Path file, int offset, Consumer<UeContext> check) {
        UeContext view = get(file, offset);
        if (view.indexing()) pendingHints.put(file, check);
        else {
            pendingHints.remove(file);
            check.accept(view);
        }
    }

    private void start() {
        if (!running && !disposed && !pending.isEmpty()) {
            running = true;
            worker.execute(this::process);
        }
    }

    private Map<Path, String> overlays() {
        return ReadAction.compute(() -> {
            var manager = FileDocumentManager.getInstance();
            Map<Path, String> result = new HashMap<>();
            for (var doc : manager.getUnsavedDocuments()) {
                VirtualFile vf = manager.getFile(doc);
                if (vf != null && vf.isInLocalFileSystem() && relevant(vf.getPath())) {
                    result.put(vf.toNioPath(), doc.getImmutableCharSequence().toString());
                }
            }
            return result;
        });
    }

    private void process() {
        Path file;
        int offset;
        Set<Path> changes;
        synchronized (this) {
            if (disposed || pending.isEmpty()) {
                running = false;
                return;
            }
            file = pending.keySet().iterator().next();
            offset = pending.remove(file);
            if (reload) index = null;
            reload = false;
            changes = Set.copyOf(dirty);
            dirty.clear();
        }
        try {
            if (disposed || project.isDisposed()) return;
            if (index == null || !index.contains(file) || !changes.isEmpty() && !index.update(changes, overlays())) {
                String base = project.getBasePath();
                index = new UeIndex(file, base == null ? null : Path.of(base),
                        project.getService(UeSettings.class).getState(), overlays(), () -> disposed || project.isDisposed());
            }
            watched = index.watched();
            publish(file, index.context(file, offset));
        } catch (ProcessCanceledException cancelled) {
            index = null;
            throw cancelled;
        } catch (CancellationException ignored) {
            index = null;
        } catch (RuntimeException ex) {
            LOG.warn("Rendering - Hydrogen could not index shader context", ex);
            index = null;
            publish(file, UeContext.empty("Indexing failed. Check paths and the IDE log."));
        } finally {
            synchronized (this) {
                running = false;
                start();
            }
        }
    }

    private synchronized void publish(Path file, UeContext context) {
        if (editors.containsKey(file) && !reload && dirty.isEmpty()) {
            contexts.put(file, context);
            var popup = pendingPopups.remove(file);
            if (popup != null) popup.run();
            var check = pendingHints.remove(file);
            if (check != null) check.accept(context);
            Integer queued = pending.get(file);
            if (queued != null && queued >= context.low && queued <= context.high) pending.remove(file);
        }
    }

    @Override public synchronized void dispose() {
        disposed = true;
        pendingHints.clear();
        pendingPopups.clear();
        worker.shutdownNow();
    }
}
