package dev.inlineconsole;

import com.intellij.execution.filters.TextConsoleBuilderFactory;
import com.intellij.execution.ui.ConsoleView;
import com.intellij.execution.ui.ConsoleViewContentType;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.DumbAwareToggleAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.CollectionListModel;
import com.intellij.ui.ColorUtil;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.DoubleClickListener;
import com.intellij.ui.EditorTextField;
import com.intellij.ui.JBColor;
import com.intellij.ui.OnePixelSplitter;
import com.intellij.ui.SearchTextField;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.EmptyIcon;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.NamedColorUtil;
import com.intellij.util.ui.StatusText;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.AbstractAction;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.event.DocumentEvent;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Font;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** The tool window's content: one row per log (repeats share a row), a filter, and the selected log in full. */
final class LogPanel extends JPanel implements Disposable {
    enum Level {
        ERROR, WARNING, LOG;

        static Level of(LogStore.Entry e) {
            return switch (e.kind()) {
                case "error", LogStore.PROBLEM -> ERROR;
                case "warn" -> WARNING;
                default -> LOG;
            };
        }
    }

    /** entry: the newest of `repeats` identical logs in a row. fileFound: its file:line can be opened. */
    record Row(LogStore.Entry entry, int repeats, boolean fileFound) {
        boolean repeatedBy(LogStore.Entry next) {
            return entry.kind().equals(next.kind()) && entry.line() == next.line() && entry.text().equals(next.text())
                    && entry.source().equals(next.source()) && Objects.equals(entry.file(), next.file())
                    && Objects.equals(entry.stack(), next.stack());
        }

        /** query: lower case. */
        boolean matches(String query, Set<Level> levels) {
            return levels.contains(Level.of(entry)) && (query.isEmpty()
                    || (entry.text() + "\n" + location() + "\n" + entry.source()).toLowerCase(Locale.ROOT).contains(query));
        }

        String location() {
            if (entry.file() == null) return "";
            String name = entry.file().substring(entry.file().replace('\\', '/').lastIndexOf('/') + 1);
            return entry.line() > 0 ? name + ":" + entry.line() : name;
        }

        /** What copying the row gives. */
        @Override
        public String toString() {
            return time(entry) + "  " + entry.source() + "  " + (entry.file() == null ? "" : location() + "  ") + entry.text()
                    + (entry.stack() == null || entry.stack().isBlank() ? "" : "\n" + entry.stack());
        }
    }

    private static final int MAX_ROWS = 5000;
    private static final int MAX_MESSAGE = 500; // characters drawn; the details show the rest
    private static final String VALUE = "value", STACK = "stack";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter SHORT_TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private final Project project;
    private final List<Row> all = new ArrayList<>();
    private final CollectionListModel<Row> shown = new CollectionListModel<>();
    private final JBList<Row> list;
    private final JBScrollPane scroll;
    private final SearchTextField search = new SearchTextField(false);
    private final Set<Level> levels = EnumSet.allOf(Level.class);
    private final OnePixelSplitter split = new OnePixelSplitter(false, 0.6f);
    private final List<LogStore.Entry> incoming = new ArrayList<>(); // waiting for the UI thread; guarded by itself
    private boolean connected; // a dev server said hello
    private boolean laidOut;
    private boolean disposed;

    private final JPanel details = new JPanel(new BorderLayout());
    private final JPanel cards = new JPanel(new CardLayout());
    private final ActionLink source = new ActionLink("", (ActionEvent e) -> openSelected());
    private final JBLabel about = plainLabel();
    private final EditorTextField value;
    private final ConsoleView stack; // a console, for its clickable stack frames
    private String copied = "";

    LogPanel(Project project) {
        super(new BorderLayout());
        this.project = project;
        list = new JBList<>(shown) {
            @Override
            public boolean getScrollableTracksViewportWidth() {
                return true; // long messages are cut to the panel's width: no sideways scrolling
            }
        };
        list.setExpandableItemsEnabled(false);
        list.setCellRenderer(new RowRenderer());
        list.setFixedCellWidth(1); // fixed sizes: otherwise every change measures every row
        useEditorFont();
        ApplicationManager.getApplication().getMessageBus().connect(this)
                .subscribe(EditorColorsManager.TOPIC, scheme -> useEditorFont());
        list.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) guarded("show the selected log", () -> {
                showSelected();
                if (split.getSecondComponent() != null) list.ensureIndexIsVisible(list.getSelectedIndex());
            });
        });
        installMouse();
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "inlineConsole.open");
        list.getActionMap().put("inlineConsole.open", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                openSelected();
            }
        });
        scroll = new JBScrollPane(list);
        scroll.setBorder(JBUI.Borders.empty());
        // logs that came before the panel had a size: start at the newest
        scroll.getViewport().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                if (laidOut || scroll.getViewport().getHeight() == 0) return;
                laidOut = true;
                scrollToEnd();
            }
        });

        value = ValuesPopup.viewer(project);
        stack = TextConsoleBuilderFactory.getInstance().createBuilder(project).getConsole();
        Disposer.register(this, stack);
        buildDetails();

        split.setHonorComponentsMinimumSize(false); // a long stack line must not squeeze the list
        split.setFirstComponent(scroll);
        add(top(), BorderLayout.NORTH);
        add(split, BorderLayout.CENTER);
        updateEmptyText();
    }

    private void useEditorFont() {
        list.setFont(EditorFontType.getGlobalPlainFont()); // the rows use the list's font
        list.setFixedCellHeight(list.getFontMetrics(list.getFont()).getHeight() + JBUI.scale(6));
    }

    JComponent focusTarget() {
        return list;
    }

    /** From any thread. */
    void add(LogStore.Entry entry) {
        synchronized (incoming) {
            incoming.add(entry);
            if (incoming.size() > 1) return; // the update already on its way takes this one too
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            List<LogStore.Entry> batch;
            synchronized (incoming) {
                batch = new ArrayList<>(incoming);
                incoming.clear();
            }
            guarded("show new logs", () -> append(batch));
        });
    }

    /** On the UI thread. */
    void append(List<LogStore.Entry> entries) {
        if (disposed) return;
        boolean follow = atEnd(); // someone reading older logs stays where they are
        List<Row> fresh = new ArrayList<>();
        boolean selectedRepeated = false;
        for (LogStore.Entry entry : entries) {
            connected |= LogStore.HELLO.equals(entry.kind());
            Row last = all.isEmpty() ? null : all.getLast();
            if (last != null && last.repeatedBy(entry)) {
                Row merged = new Row(entry, last.repeats() + 1, last.fileFound());
                all.set(all.size() - 1, merged);
                if (!fresh.isEmpty() && fresh.getLast() == last) fresh.set(fresh.size() - 1, merged);
                else if (shown.getSize() > 0 && shown.getElementAt(shown.getSize() - 1) == last) {
                    shown.setElementAt(merged, shown.getSize() - 1);
                    selectedRepeated |= list.isSelectedIndex(shown.getSize() - 1);
                }
            } else {
                Row row = new Row(entry, 1, findFile(entry) != null);
                all.add(row);
                if (row.matches(query(), levels)) fresh.add(row);
            }
        }
        if (selectedRepeated) showSelected(); // replacing a row doesn't count as a selection change
        if (!fresh.isEmpty()) shown.add(fresh);
        List<Row> old = all.subList(0, Math.max(0, all.size() - MAX_ROWS));
        for (Row row : old) {
            if (shown.getSize() > 0 && shown.getElementAt(0) == row) shown.remove(0);
        }
        old.clear();
        updateEmptyText();
        if (follow) scrollToEnd();
    }

    /** On the UI thread. */
    void clear() {
        synchronized (incoming) {
            incoming.clear();
        }
        all.clear();
        shown.removeAll();
        updateEmptyText();
    }

    @Override
    public void dispose() {
        disposed = true;
    }

    // --- the top bar: filter text and levels

    private JComponent top() {
        search.getTextEditor().getEmptyText().setText("Filter by text or file");
        search.addDocumentListener(new DocumentAdapter() {
            @Override
            protected void textChanged(@NotNull DocumentEvent e) {
                guarded("filter the logs", LogPanel.this::refilter);
            }
        });
        DefaultActionGroup group = new DefaultActionGroup(
                new LevelToggle("Errors", AllIcons.General.Error, Level.ERROR),
                new LevelToggle("Warnings", AllIcons.General.Warning, Level.WARNING),
                new LevelToggle("Logs", AllIcons.General.Information, Level.LOG));
        ActionToolbar toolbar = ActionManager.getInstance().createActionToolbar("InlineConsole.Levels", group, true);
        toolbar.setTargetComponent(list);
        JPanel bar = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        bar.setBorder(JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(2, 8)));
        search.setPreferredSize(JBUI.size(280, search.getPreferredSize().height));
        JPanel left = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        left.add(search, BorderLayout.WEST);
        left.add(toolbar.getComponent(), BorderLayout.CENTER);
        bar.add(left, BorderLayout.WEST);
        return bar;
    }

    private final class LevelToggle extends DumbAwareToggleAction {
        private final Level level;

        LevelToggle(String name, Icon icon, Level level) {
            super(name, "Show or hide " + name.toLowerCase(Locale.ROOT), icon);
            this.level = level;
        }

        @Override
        public boolean isSelected(@NotNull AnActionEvent e) {
            return levels.contains(level);
        }

        @Override
        public void setSelected(@NotNull AnActionEvent e, boolean state) {
            if (state) levels.add(level);
            else levels.remove(level);
            refilter();
        }

        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
        }
    }

    private String query() {
        return search.getText().trim().toLowerCase(Locale.ROOT);
    }

    private void refilter() {
        Row selected = list.getSelectedValue();
        String query = query();
        shown.replaceAll(all.stream().filter(row -> row.matches(query, levels)).toList());
        int index = selected == null ? -1 : shown.getItems().indexOf(selected);
        if (index >= 0) {
            list.setSelectedIndex(index);
            list.ensureIndexIsVisible(index);
        } else {
            list.clearSelection();
            scrollToEnd();
        }
        updateEmptyText();
    }

    private void updateEmptyText() {
        StatusText text = list.getEmptyText();
        if (!all.isEmpty()) {
            text.setText("No logs match the filter");
            return;
        }
        text.setText(connected ? "New logs show up here" : "Waiting for logs");
        if (!connected) {
            text.appendLine("Vite and Next.js: keep Auto-Connect (the lightning button above) on, or add Inline Console to the config");
            text.appendLine("Restart the dev server; its terminal should say \"connected to WebStorm\"");
            text.appendLine("Then open the app so it runs some console.log calls");
        }
        text.appendLine("Hover a value at the end of a line to see its values in full");
        text.appendLine(LogStore.getInstance().status());
    }

    // --- the list

    private boolean atEnd() {
        JScrollBar bar = scroll.getVerticalScrollBar();
        return !laidOut || bar.getValue() + bar.getVisibleAmount() >= bar.getMaximum() - list.getFixedCellHeight();
    }

    private void scrollToEnd() {
        if (shown.getSize() > 0) list.ensureIndexIsVisible(shown.getSize() - 1);
    }

    private void installMouse() {
        MouseAdapter links = new MouseAdapter() {
            @Override
            public void mouseMoved(MouseEvent e) {
                list.setCursor(Cursor.getPredefinedCursor(linkAt(e.getPoint()) != null ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                Row row = e.getButton() == MouseEvent.BUTTON1 && e.getClickCount() == 1 ? linkAt(e.getPoint()) : null;
                if (row != null) open(row);
            }
        };
        list.addMouseListener(links);
        list.addMouseMotionListener(links);
        new DoubleClickListener() {
            @Override
            protected boolean onDoubleClick(@NotNull MouseEvent e) {
                if (linkAt(e.getPoint()) != null) return false; // its first click opened it
                openSelected();
                return true;
            }
        }.installOn(list);
    }

    // the row whose file:line is under the point
    private @Nullable Row linkAt(Point p) {
        int index = list.locationToIndex(p);
        Rectangle bounds = index < 0 ? null : list.getCellBounds(index, index);
        if (bounds == null || !bounds.contains(p)) return null;
        Row row = shown.getElementAt(index);
        int width = list.getFontMetrics(list.getFont()).stringWidth(row.location()) + JBUI.scale(RowRenderer.SIDE);
        return row.fileFound() && p.x >= bounds.x + bounds.width - width ? row : null;
    }

    private void openSelected() {
        Row row = list.getSelectedValue();
        if (row != null) open(row);
    }

    private void open(Row row) {
        guarded("open the source line", () -> {
            VirtualFile file = project.isDisposed() ? null : findFile(row.entry());
            if (file != null) new OpenFileDescriptor(project, file, Math.max(0, row.entry().line() - 1), 0).navigate(true);
        });
    }

    private static @Nullable VirtualFile findFile(LogStore.Entry entry) {
        return entry.file() == null ? null : LocalFileSystem.getInstance().findFileByPath(entry.file().replace('\\', '/'));
    }

    /** Level icon, time, message (cut with "…"), then ×N, where it ran (unless a browser) and file:line. */
    static final class RowRenderer extends JPanel implements ListCellRenderer<Row> {
        static final int SIDE = 10; // space at both ends, before scaling
        private final JBLabel time = plainLabel();
        private final JBLabel message = plainLabel();
        private final JBLabel repeats = plainLabel();
        private final JBLabel origin = plainLabel();
        private final JBLabel location = plainLabel();

        RowRenderer() {
            super(new BorderLayout(JBUI.scale(10), 0));
            setBorder(JBUI.Borders.empty(0, SIDE));
            for (JBLabel label : List.of(repeats, origin)) label.setBorder(JBUI.Borders.emptyRight(10));
            JPanel end = new JPanel(new BorderLayout());
            end.setOpaque(false);
            end.add(repeats, BorderLayout.WEST);
            end.add(origin, BorderLayout.CENTER);
            end.add(location, BorderLayout.EAST);
            add(time, BorderLayout.WEST);
            add(message, BorderLayout.CENTER);
            add(end, BorderLayout.EAST);
            time.setIconTextGap(JBUI.scale(8));
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends Row> list, Row row, int index, boolean selected, boolean cellFocused) {
            LogStore.Entry e = row.entry();
            boolean focused = list.hasFocus();
            Color level = InlineLinePainter.color(e.kind());
            Color background = JBUI.CurrentTheme.List.background(selected, focused);
            setBackground(selected || level == null ? background : ColorUtil.mix(background, level, 0.08));
            // on the focused selection color, only the theme's own text color is sure to be readable
            Color strong = selected && focused ? JBUI.CurrentTheme.List.foreground(true, true) : null;
            Color dim = strong != null ? strong : NamedColorUtil.getInactiveTextColor();
            boolean system = LogStore.HELLO.equals(e.kind()) || LogStore.NOTE.equals(e.kind());

            for (JBLabel label : List.of(time, message, origin, location)) label.setFont(list.getFont());
            repeats.setFont(list.getFont().deriveFont(Font.BOLD));
            time.setIcon(icon(e.kind()));
            time.setText(SHORT_TIME.format(Instant.ofEpochMilli(e.ts())));
            time.setForeground(dim);
            message.setText((LogStore.PROBLEM.equals(e.kind()) ? "Inline Console problem: " : "") + ValuesPopup.oneLine(e.text(), MAX_MESSAGE));
            message.setForeground(strong != null ? strong : level != null ? level : system ? dim : JBUI.CurrentTheme.List.foreground(selected, focused));
            show(repeats, row.repeats() > 1 ? "×" + row.repeats() : "", strong != null ? strong : level != null ? level : dim);
            show(origin, system || "browser".equals(e.source()) || "ide".equals(e.source()) ? "" : e.source(), dim);
            show(location, row.location(), strong != null ? strong : row.fileFound() ? JBUI.CurrentTheme.Link.Foreground.ENABLED : dim);
            // what a screen reader says for the row
            getAccessibleContext().setAccessibleName(Level.of(e).name().toLowerCase(Locale.ROOT) + " " + time.getText() + " " + message.getText()
                    + " " + repeats.getText() + " " + location.getText());
            return this;
        }

        private static void show(JBLabel label, String text, Color color) {
            label.setVisible(!text.isEmpty());
            label.setText(text);
            label.setForeground(color);
        }

        private static Icon icon(String kind) {
            return switch (kind) {
                case "error" -> AllIcons.General.Error;
                case "warn", LogStore.PROBLEM -> AllIcons.General.Warning;
                case LogStore.HELLO -> AllIcons.General.InspectionsOK;
                default -> EmptyIcon.ICON_16;
            };
        }
    }

    // --- the selected log in full

    private void buildDetails() {
        JPanel header = new JPanel(new BorderLayout(JBUI.scale(10), 0));
        header.setBorder(JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(5, 10)));
        source.putClientProperty("html.disable", true);
        about.setForeground(NamedColorUtil.getInactiveTextColor());
        header.add(ValuesPopup.title(source, about), BorderLayout.CENTER);
        header.add(ValuesPopup.links(
                new ActionLink("Copy", (ActionEvent e) -> ValuesPopup.copy(copied)),
                new ActionLink("Close", (ActionEvent e) -> list.clearSelection())), BorderLayout.EAST);
        cards.add(value, VALUE);
        cards.add(stack.getComponent(), STACK);
        details.add(header, BorderLayout.NORTH);
        details.add(cards, BorderLayout.CENTER);
    }

    private void showSelected() {
        Row row = list.getSelectedIndices().length == 1 ? list.getSelectedValue() : null;
        if (row == null) {
            split.setSecondComponent(null);
            return;
        }
        LogStore.Entry e = row.entry();
        source.setText(row.location());
        source.setVisible(e.file() != null);
        source.setEnabled(row.fileFound());
        boolean hasStack = e.stack() != null && !e.stack().isBlank();
        // the log keeps one-line texts; a line's recent values are kept in full, until the file is edited
        LogStore.Entry full = e.file() == null ? null : LogStore.getInstance().values(e.file(), e.line()).stream()
                .filter(v -> v.ts() == e.ts() && v.text().equals(e.text())).findFirst().orElse(null);
        boolean shortened = !hasStack && full == null && e.text().contains("…"); // the client marks what it left out
        about.setText(time(e) + (shortened ? "  ·  shortened" : "") + (row.repeats() > 1 ? "  ·  ×" + row.repeats() : "")
                + (e.source().isEmpty() ? "" : "  ·  " + e.source()));
        about.setToolTipText(about.getText() + (shortened ? "  ·  only the short form is left: the file changed or newer values took its place" : ""));
        LogStore.Entry shownEntry = full == null ? e : full;
        String text = hasStack ? e.text() + "\n\n" + e.stack() : ValuesPopup.fullText(shownEntry);
        if (split.getSecondComponent() != null && text.equals(copied)) return; // a repeat: keep the reader's place
        copied = text;
        if (hasStack) {
            stack.clear();
            stack.print(e.text() + "\n\n", ConsoleViewContentType.ERROR_OUTPUT);
            stack.print(e.stack() + "\n", ConsoleViewContentType.NORMAL_OUTPUT);
            stack.scrollTo(0);
        } else {
            ValuesPopup.showIn(value, shownEntry);
        }
        ((CardLayout) cards.getLayout()).show(cards, hasStack ? STACK : VALUE);
        if (split.getSecondComponent() == null) split.setSecondComponent(details);
    }

    // --- shared bits

    /** A label for logged text: never read as HTML, which could load images from anywhere. */
    static JBLabel plainLabel() {
        JBLabel label = new JBLabel();
        label.putClientProperty("html.disable", true);
        return label;
    }

    static String time(LogStore.Entry e) {
        return TIME.format(Instant.ofEpochMilli(e.ts()));
    }

    private static void guarded(String what, Runnable action) {
        ValuesPopup.guarded(what, action);
    }

    /** Self-check, run by build.ps1 through AutoConnect. */
    static void selfCheck() {
        LogStore.Entry log = entry("log", "Hello World", 8);
        Row row = new Row(log, 1, false);
        AutoConnect.check(row.repeatedBy(entry("log", "Hello World", 8)), "groups the same log from the same line");
        AutoConnect.check(!row.repeatedBy(entry("log", "Hello World", 9)) && !row.repeatedBy(entry("warn", "Hello World", 8))
                && !row.repeatedBy(entry("log", "Bye", 8)), "keeps different logs apart");
        Set<Level> every = EnumSet.allOf(Level.class);
        AutoConnect.check(row.location().equals("app.js:8") && row.matches("", every) && row.matches("world", every)
                && row.matches("app.js:8", every) && !row.matches("nope", every), "filters by text and file");
        AutoConnect.check(!row.matches("", EnumSet.of(Level.ERROR)) && new Row(entry("error", "x", 1), 1, false).matches("", EnumSet.of(Level.ERROR)),
                "filters by level");
    }

    private static LogStore.Entry entry(String kind, String text, int line) {
        return new LogStore.Entry(kind, "C:\\x\\app.js", line, text, List.of(), null, 0, "browser", 1);
    }
}
