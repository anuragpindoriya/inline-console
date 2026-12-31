package dev.inlineconsole;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.DumbAwareToggleAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/** "Inline Console" tool window: every log of this project, newest at the bottom (see LogPanel). */
public final class LogToolWindowFactory implements ToolWindowFactory, DumbAware {
    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        LogStore store = LogStore.getInstance();
        LogPanel panel = new LogPanel(project);
        Content content = ContentFactory.getInstance().createContent(panel, "", false);
        content.setPreferredFocusableComponent(panel.focusTarget());
        Disposer.register(content, panel);
        toolWindow.getContentManager().addContent(content);
        toolWindow.setTitleActions(List.of(new DumbAwareAction("Clear", "Clear inline values and logs", AllIcons.Actions.GC) {
            @Override
            public void actionPerformed(@NotNull AnActionEvent e) {
                store.clear();
            }
        }, new DumbAwareToggleAction("Auto-Connect Vite and Next.js", "Hook this project's Vite or Next.js dev server with no config change", AllIcons.Actions.Lightning) {
            @Override
            public boolean isSelected(@NotNull AnActionEvent e) {
                return AutoConnect.enabled();
            }

            @Override
            public void setSelected(@NotNull AnActionEvent e, boolean state) {
                AutoConnect.setEnabled(state);
            }

            @Override
            public @NotNull ActionUpdateThread getActionUpdateThread() {
                return ActionUpdateThread.BGT;
            }
        }));

        content.setDisplayName(store.listening() ? "waiting for a dev server" : "not listening");
        String base = project.getBasePath();
        List<LogStore.Entry> history = store.history().stream().filter(entry -> belongs(entry, base)).toList();
        history.forEach(entry -> nameAfter(entry, content));
        panel.append(history);
        ApplicationManager.getApplication().getMessageBus().connect(content).subscribe(LogStore.TOPIC, new LogStore.Listener() {
            @Override
            public void added(LogStore.Entry entry) {
                if (!belongs(entry, base)) return;
                panel.add(entry);
                if (LogStore.HELLO.equals(entry.kind())) ApplicationManager.getApplication().invokeLater(() -> nameAfter(entry, content));
            }

            @Override
            public void cleared() {
                // at once when possible: queued, it would also wipe logs that came after the click
                if (ApplicationManager.getApplication().isDispatchThread()) panel.clear();
                else ApplicationManager.getApplication().invokeLater(panel::clear);
            }
        });
    }

    // the tab says what is connected
    private static void nameAfter(LogStore.Entry entry, Content content) {
        if (LogStore.HELLO.equals(entry.kind())) content.setDisplayName(entry.source() + " connected");
    }

    // Entries without a location (e.g. warnings from libraries) show in every project.
    private static boolean belongs(LogStore.Entry entry, String base) {
        return entry.file() == null || base == null || LogStore.key(entry.file()).startsWith(LogStore.key(base) + "/");
    }
}
