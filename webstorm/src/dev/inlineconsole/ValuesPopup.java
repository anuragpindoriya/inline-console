package dev.inlineconsole;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.LogicalPosition;
import com.intellij.openapi.editor.event.EditorEventMulticaster;
import com.intellij.openapi.editor.event.EditorMouseEvent;
import com.intellij.openapi.editor.event.EditorMouseEventArea;
import com.intellij.openapi.editor.event.EditorMouseListener;
import com.intellij.openapi.editor.event.EditorMouseMotionListener;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.fileTypes.PlainTextFileType;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.Ref;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.CollectionListModel;
import com.intellij.ui.EditorTextField;
import com.intellij.ui.JBColor;
import com.intellij.ui.OnePixelSplitter;
import com.intellij.ui.WindowMoveListener;
import com.intellij.ui.awt.RelativePoint;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBFont;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.NamedColorUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.AbstractAction;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

/**
 * Hovering (or clicking) the inline value after a line's code opens that line's recent values:
 * a list, newest first, and the selected value in full (objects as pretty JSON), with Copy / Copy all.
 * Each row has a delete button (or the Delete key); Clear line forgets all of the line's values.
 */
final class ValuesPopup implements EditorMouseMotionListener, EditorMouseListener {
    private record Target(Editor editor, VirtualFile file, int line, Point point) {
        String key() {
            return LogStore.key(file.getPath()) + ":" + line;
        }
    }

    private final Timer hoverDelay = new Timer(400, e -> showPending());
    private @Nullable Target pending;
    private @Nullable JBPopup popup;
    private @Nullable String popupKey;

    static void install(Disposable parent) {
        ValuesPopup listener = new ValuesPopup();
        listener.hoverDelay.setRepeats(false);
        EditorEventMulticaster multicaster = EditorFactory.getInstance().getEventMulticaster();
        multicaster.addEditorMouseMotionListener(listener, parent);
        multicaster.addEditorMouseListener(listener, parent);
        Disposer.register(parent, listener.hoverDelay::stop);
    }

    // Mouse handlers run for every editor: any failure is reported, never thrown into the editor.
    static void guarded(String what, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            LogStore.rethrowControlFlow(e);
            LogStore.getInstance().problem("couldn't " + what, e);
        }
    }

    @Override
    public void mouseMoved(@NotNull EditorMouseEvent e) {
        guarded("track the mouse over inline values", () -> onMove(e));
    }

    @Override
    public void mouseClicked(@NotNull EditorMouseEvent e) {
        guarded("open the values popup", () -> onClick(e));
    }

    private void onMove(EditorMouseEvent e) {
        Target target = target(e);
        if (target == null) {
            hoverDelay.stop();
            pending = null;
            return;
        }
        if (popup != null && popup.isVisible() && target.key().equals(popupKey)) return;
        pending = target;
        hoverDelay.restart();
    }

    private void onClick(EditorMouseEvent e) {
        Target target = target(e);
        if (target == null) return;
        hoverDelay.stop();
        show(target);
    }

    private void showPending() {
        Target target = pending;
        if (target != null) guarded("open the values popup", () -> show(target));
    }

    // Only the space after a line's code, where the inline value is drawn, on lines that logged something.
    private static @Nullable Target target(EditorMouseEvent e) {
        if (e.getArea() != EditorMouseEventArea.EDITING_AREA) return null;
        Editor editor = e.getEditor();
        VirtualFile file = FileDocumentManager.getInstance().getFile(editor.getDocument());
        if (editor.getProject() == null || file == null) return null;
        Point point = e.getMouseEvent().getPoint();
        Document document = editor.getDocument();
        int line = editor.xyToLogicalPosition(point).line;
        if (line < 0 || line >= document.getLineCount()) return null;
        if (point.x < editor.offsetToXY(document.getLineEndOffset(line)).x + JBUI.scale(12)) return null;
        if (LogStore.getInstance().latest(file.getPath(), line + 1) == null) return null;
        return new Target(editor, file, line + 1, point);
    }

    private void show(Target target) {
        Editor editor = target.editor();
        Project project = editor.getProject();
        LogStore store = LogStore.getInstance();
        String path = target.file().getPath();
        List<LogStore.Entry> entries = store.values(path, target.line());
        if (entries.isEmpty() || project == null || editor.isDisposed()) return;
        if (popup != null) popup.cancel();
        Ref<JBPopup> self = new Ref<>();

        CollectionListModel<LogStore.Entry> model = new CollectionListModel<>(entries);
        JBList<LogStore.Entry> list = new JBList<>(model) {
            @Override
            public boolean getScrollableTracksViewportWidth() {
                return true; // long rows get cut, so each row's delete button stays in view
            }

            @Override
            protected String itemToText(int index, LogStore.Entry e) {
                return fullText(e); // what Ctrl+C copies
            }
        };
        list.setExpandableItemsEnabled(false); // the full-row tooltip would cover the delete button
        RowRenderer rows = new RowRenderer();
        list.setCellRenderer(rows);
        list.setFixedCellHeight(list.getFontMetrics(EditorFontType.getGlobalPlainFont()).getHeight() + JBUI.scale(8));
        JBLabel count = new JBLabel(countText(entries));

        // the store renumbers newer values after a delete, so the list is reloaded from it
        IntConsumer delete = index -> guarded("delete the value", () -> {
            if (index < 0 || index >= model.getSize()) return;
            store.remove(path, target.line(), model.getElementAt(index));
            List<LogStore.Entry> fresh = store.values(path, target.line());
            if (fresh.isEmpty()) {
                self.get().cancel();
                return;
            }
            model.replaceAll(fresh);
            list.setSelectedIndex(Math.min(index, fresh.size() - 1));
            count.setText(countText(fresh));
            count.setToolTipText(count.getText());
        });
        MouseAdapter deleteButtons = new MouseAdapter() {
            @Override
            public void mouseMoved(MouseEvent ev) {
                guarded("track the delete buttons", () -> {
                    int index = deleteButtonAt(list, ev.getPoint());
                    if (index != rows.hovered) {
                        rows.hovered = index;
                        list.repaint();
                    }
                    list.setCursor(Cursor.getPredefinedCursor(index >= 0 ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                });
            }

            @Override
            public void mouseExited(MouseEvent ev) {
                rows.hovered = -1;
                list.repaint();
            }

            @Override
            public void mouseClicked(MouseEvent ev) {
                int index = deleteButtonAt(list, ev.getPoint());
                if (index >= 0) delete.accept(index);
            }
        };
        list.addMouseListener(deleteButtons);
        list.addMouseMotionListener(deleteButtons);
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "inlineConsole.deleteValue");
        list.getActionMap().put("inlineConsole.deleteValue", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent ev) {
                delete.accept(list.getSelectedIndex());
            }
        });
        EditorTextField viewer = viewer(project);
        list.addListSelectionListener(ev -> guarded("show the selected value", () -> {
            LogStore.Entry selected = list.getSelectedValue();
            if (!ev.getValueIsAdjusting() && selected != null) showIn(viewer, selected);
        }));
        list.setSelectedIndex(0);

        ActionLink copy = new ActionLink("Copy", (ActionEvent ev) -> guarded("copy the value", () -> {
            LogStore.Entry selected = list.getSelectedValue();
            if (selected != null) copy(fullText(selected));
        }));
        ActionLink copyAll = new ActionLink("Copy all", (ActionEvent ev) -> guarded("copy all values", () -> copy(model.getItems().stream()
                .map(e -> "// " + LogPanel.time(e) + "\n" + fullText(e))
                .collect(Collectors.joining("\n\n")))));
        copyAll.setVisible(entries.size() > 1);
        ActionLink clear = new ActionLink("Clear line", (ActionEvent ev) -> guarded("clear the line", () -> {
            store.clearLine(path, target.line());
            self.get().cancel();
        }));
        clear.setToolTipText("Remove every value logged at this line. The Inline Console tab keeps its log.");

        JBLabel name = LogPanel.plainLabel();
        name.setText(target.file().getName() + ":" + target.line());
        name.setFont(JBFont.label().asBold());
        count.setToolTipText(count.getText());
        count.setForeground(NamedColorUtil.getInactiveTextColor());
        JPanel header = new JPanel(new BorderLayout(JBUI.scale(10), 0));
        header.setBorder(JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12)));
        header.add(title(name, count), BorderLayout.CENTER);
        header.add(links(copy, copyAll, clear), BorderLayout.EAST);
        WindowMoveListener move = new WindowMoveListener(header);
        move.installTo(header);
        move.installTo(count); // its tooltip keeps the mouse from the header

        // as big as its content needs, within limits: a single value gets no list, a short one no empty space
        int width = JBUI.scale(640);
        int listHeight = entries.size() == 1 ? 0 : list.getFixedCellHeight() * Math.min(entries.size(), MAX_ROWS_SHOWN) + JBUI.scale(4);
        int columns = Math.max(1, width / Math.max(1, editor.getContentComponent().getFontMetrics(EditorFontType.getGlobalPlainFont()).charWidth('m')));
        long lines = entries.stream().mapToLong(e -> fullText(e).lines().mapToLong(l -> 1 + l.length() / columns).sum()).max().orElse(1);
        int viewerHeight = (int) Math.clamp(lines + 1, 3, MAX_LINES_SHOWN) * editor.getLineHeight();
        JComponent content = viewer;
        if (listHeight > 0) {
            JBScrollPane rowsPane = new JBScrollPane(list);
            rowsPane.setBorder(JBUI.Borders.empty());
            OnePixelSplitter split = new OnePixelSplitter(true, (float) listHeight / (listHeight + viewerHeight));
            split.setFirstComponent(rowsPane);
            split.setSecondComponent(viewer);
            content = split;
        }
        JPanel panel = new JPanel(new BorderLayout());
        panel.add(header, BorderLayout.NORTH);
        panel.add(content, BorderLayout.CENTER);
        panel.setPreferredSize(new Dimension(width, header.getPreferredSize().height + listHeight + viewerHeight));

        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, listHeight > 0 ? list : viewer)
                .setResizable(true)
                .setMovable(true)
                .setRequestFocus(false)
                .setCancelOnClickOutside(true)
                .setCancelKeyEnabled(true)
                .setCancelOnMouseOutCallback(ev -> !overLine(target, ev) && !nearPopup(target, panel, ev))
                .setMinSize(JBUI.size(320, 120))
                .createPopup();
        self.set(popup);
        popupKey = target.key();
        int belowLine = editor.logicalPositionToXY(new LogicalPosition(target.line(), 0)).y;
        popup.show(new RelativePoint(editor.getContentComponent(), new Point(target.point().x, belowLine)));
        scrollToTop(viewer);
    }

    private static String countText(List<LogStore.Entry> entries) {
        int hits = entries.get(0).hits();
        return hits > entries.size()
                ? "latest " + entries.size() + " of " + hits + " values, newest first"
                : entries.size() == 1 ? LogPanel.time(entries.get(0)) : entries.size() + " values, newest first";
    }

    private static final int MAX_ROWS_SHOWN = 5, MAX_LINES_SHOWN = 16; // before the list and the value scroll

    /** A value's row: its time and one-line text, then a delete button. */
    private static final class RowRenderer implements ListCellRenderer<LogStore.Entry> {
        static final int DELETE_WIDTH = 28; // icon plus padding, before scaling
        private final JBLabel time = LogPanel.plainLabel();
        private final JBLabel text = LogPanel.plainLabel();
        private final JBLabel delete = new JBLabel();
        private final JPanel row = new JPanel(new BorderLayout(JBUI.scale(10), 0));
        int hovered = -1; // row whose delete button is under the mouse

        RowRenderer() {
            Font font = EditorFontType.getGlobalPlainFont();
            time.setFont(font);
            text.setFont(font);
            time.setBorder(JBUI.Borders.emptyLeft(12));
            delete.setBorder(JBUI.Borders.empty(0, 6));
            row.add(time, BorderLayout.WEST);
            row.add(text, BorderLayout.CENTER);
            row.add(delete, BorderLayout.EAST);
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends LogStore.Entry> list, LogStore.Entry e, int index,
                                                      boolean selected, boolean focused) {
            // always the quiet selection color: the popup opens on hover, it shouldn't shout
            row.setBackground(JBUI.CurrentTheme.List.background(selected, false));
            time.setText(LogPanel.time(e));
            time.setForeground(NamedColorUtil.getInactiveTextColor());
            text.setText(oneLine(e.text(), 160));
            Color level = InlineLinePainter.color(e.kind());
            text.setForeground(level != null ? level : JBUI.CurrentTheme.List.foreground(selected, false));
            delete.setIcon(index == hovered ? AllIcons.Actions.CloseHovered : AllIcons.Actions.Close);
            row.setToolTipText(index == hovered ? "Delete this value (Delete key)" : null);
            row.getAccessibleContext().setAccessibleName(time.getText() + " " + text.getText());
            return row;
        }
    }

    // index of the row whose delete button is under the point, or -1
    private static int deleteButtonAt(JList<?> list, Point p) {
        int index = list.locationToIndex(p);
        Rectangle row = index < 0 ? null : list.getCellBounds(index, index);
        return row != null && row.contains(p) && p.x >= row.x + row.width - JBUI.scale(RowRenderer.DELETE_WIDTH) ? index : -1;
    }

    // the viewer's editor is created lazily, so scroll once it exists
    private static void scrollToTop(EditorTextField viewer) {
        viewer.setCaretPosition(0);
        SwingUtilities.invokeLater(() -> {
            Editor ed = viewer.getEditor();
            if (ed != null) ed.getScrollingModel().scrollVertically(0);
        });
    }

    // forgiving zone around the popup, stretched up to the logged line, so moving toward it doesn't close it
    private static boolean nearPopup(Target target, JComponent panel, MouseEvent ev) {
        if (!panel.isShowing()) return false;
        Rectangle zone = new Rectangle(panel.getLocationOnScreen(), panel.getSize());
        zone.grow(JBUI.scale(40), JBUI.scale(40));
        Component content = target.editor().getContentComponent();
        if (content.isShowing()) {
            int lineTop = content.getLocationOnScreen().y
                    + target.editor().logicalPositionToXY(new LogicalPosition(target.line() - 1, 0)).y;
            zone.add(new Point(zone.x, lineTop));
        }
        return zone.contains(ev.getLocationOnScreen());
    }

    // keeps the popup open while the mouse is still on the line it came from
    private static boolean overLine(Target target, MouseEvent ev) {
        Component content = target.editor().getContentComponent();
        if (!content.isShowing() || ev.getComponent() == null || !ev.getComponent().isShowing()) return false;
        Point p = SwingUtilities.convertPoint(ev.getComponent(), ev.getPoint(), content);
        return p.x >= 0 && p.x <= content.getWidth() && target.editor().xyToLogicalPosition(p).line == target.line() - 1;
    }

    static String fullText(LogStore.Entry e) {
        String text = e.values().isEmpty() ? e.text() : String.join("\n\n", e.values());
        if (e.values().isEmpty() && e.stack() != null && !e.stack().isBlank()) text += "\n\n" + e.stack();
        return StringUtil.convertLineSeparators(text);
    }

    // JSON highlighting when every argument is an object/array; JS when objects are mixed with labels.
    private static FileType fileType(LogStore.Entry e) {
        long objects = e.values().stream().map(String::trim).filter(v -> v.startsWith("{") || v.startsWith("[")).count();
        if (objects == 0) return PlainTextFileType.INSTANCE;
        return FileTypeManager.getInstance().getFileTypeByExtension(objects == e.values().size() ? "json" : "js");
    }

    static String oneLine(String text, int max) {
        // cut before the regex too: a text can be huge, and this runs while painting
        String line = (text.length() > max * 4 ? text.substring(0, max * 4) : text).replaceAll("\\s+", " ").trim();
        return line.length() > max || text.length() > max * 4 ? line.substring(0, Math.min(max, line.length())) + "…" : line;
    }

    static void copy(String text) {
        CopyPasteManager.getInstance().setContents(new StringSelection(text));
    }

    /** A name and a dim note after it; when space is short they get cut instead of running into the links. */
    static JPanel title(JComponent name, JBLabel note) {
        JPanel row = new JPanel(new BorderLayout(JBUI.scale(10), 0));
        row.setOpaque(false);
        row.add(name, BorderLayout.WEST);
        row.add(note, BorderLayout.CENTER);
        return row;
    }

    /** Text links in a row, e.g. Copy and Close. */
    static JPanel links(ActionLink... links) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.RIGHT, JBUI.scale(12), 0));
        row.setOpaque(false);
        for (ActionLink link : links) row.add(link);
        return row;
    }

    /** A read-only editor for a value in full; fill it with showIn. */
    static EditorTextField viewer(Project project) {
        EditorTextField viewer = new EditorTextField(EditorFactory.getInstance().createDocument(""), project,
                PlainTextFileType.INSTANCE, true, false);
        viewer.addSettingsProvider(ed -> {
            ed.setVerticalScrollbarVisible(true);
            ed.setHorizontalScrollbarVisible(true);
            ed.setBorder(JBUI.Borders.empty(4, 8));
            ed.getSettings().setUseSoftWraps(true);
            ed.getSettings().setLineNumbersShown(false);
            ed.getSettings().setFoldingOutlineShown(true);
        });
        return viewer;
    }

    static void showIn(EditorTextField viewer, LogStore.Entry entry) {
        viewer.setNewDocumentAndFileType(fileType(entry), EditorFactory.getInstance().createDocument(fullText(entry)));
        scrollToTop(viewer);
    }
}
