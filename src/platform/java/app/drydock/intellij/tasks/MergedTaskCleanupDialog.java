package app.drydock.intellij.tasks;

import app.drydock.delayedtasks.MergedTaskCleanup.OrphanUnit;
import app.drydock.delayedtasks.MergedTaskCleanup.Plan;
import app.drydock.delayedtasks.MergedTaskCleanup.Unit;
import app.drydock.tasks.MergedTaskRules.OrphanReason;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import org.jetbrains.annotations.Nullable;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JPanel;

import java.awt.Component;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.List;

/**
 * "Clean up merged tasks": one checkbox per merged-but-not-done task and
 * per orphan {@code dd/} worktree or branch, every row checked, plus the
 * two scope choices (remove worktrees; also delete branches). The confirm
 * is the HUMAN actor of every close -- exactly what a done_by: human task
 * needs to leave review -- and the removal pass keeps each worktree the
 * not-clean guard refuses, naming it in the report.
 */
final class MergedTaskCleanupDialog extends DialogWrapper {

    private static final int WIDTH = 520;

    private final Plan plan;
    private final List<Row<Unit>> unitRows = new ArrayList<>();
    private final List<Row<OrphanUnit>> orphanRows = new ArrayList<>();
    private final JBCheckBox removeWorktrees = new JBCheckBox("Remove worktrees", true);
    private final JBCheckBox deleteBranches = new JBCheckBox("Also delete dd/ branches", true);

    MergedTaskCleanupDialog(Project project, Plan plan) {
        super(project, true);
        this.plan = plan;
        setTitle("Clean up merged tasks");
        setOKButtonText("Close Selected");
        init();
        refresh();
    }

    /** One offered row: the checkbox and the object it selects. */
    private record Row<T>(JBCheckBox box, T target) {
        boolean selected() {
            return box.isSelected();
        }
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {
        JPanel root = new JPanel() {
            @Override
            public Dimension getPreferredSize() {
                Dimension natural = super.getPreferredSize();
                return new Dimension(Math.max(natural.width, JBUI.scale(WIDTH)), natural.height);
            }
        };
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));

        JBLabel summary = new JBLabel("<html><div style=\"width:" + JBUI.scale(WIDTH - 40) + "px\">"
                + plan.units().size() + " task(s) whose work has merged but that are not done, and "
                + plan.orphans().size() + " orphan worktree(s)/branch(es). Closing marks a task done"
                + " (your confirm is the human's); the worktrees and branches listed have already"
                + " merged, so nothing unlanded is ever removed.</div></html>");
        summary.setAlignmentX(Component.LEFT_ALIGNMENT);
        root.add(summary);

        root.add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)));
        root.add(sectionLabel("Merged, not done"));
        for (Unit unit : plan.units()) {
            JBCheckBox box = new JBCheckBox(rowText(unit.title(), unit.status().storedName()
                    + (unit.prNumber().map(n -> ", PR #" + n).orElse(""))
                    + unit.worktree().map(w -> ", " + w).orElse("")), true);
            box.setAlignmentX(Component.LEFT_ALIGNMENT);
            unitRows.add(new Row<>(box, unit));
            root.add(box);
        }
        if (plan.units().isEmpty()) {
            root.add(hint("No task is merged-but-not-done here.", 0));
        }

        root.add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)));
        root.add(sectionLabel("Orphan worktrees and branches"));
        for (OrphanUnit orphan : plan.orphans()) {
            String label = orphan.worktree().map(path -> path + " (" + orphan.branch().orElse("?") + ")")
                    .orElseGet(() -> "branch " + orphan.branch().orElse("?"));
            JBCheckBox box = new JBCheckBox(rowText(label,
                    orphan.reason() == OrphanReason.NO_TASK ? "no task" : "task done/dropped"),
                    true);
            box.setAlignmentX(Component.LEFT_ALIGNMENT);
            orphanRows.add(new Row<>(box, orphan));
            root.add(box);
        }
        if (plan.orphans().isEmpty()) {
            root.add(hint("No orphan worktree or branch here.", 0));
        }

        root.add(javax.swing.Box.createVerticalStrut(JBUI.scale(12)));
        removeWorktrees.setAlignmentX(Component.LEFT_ALIGNMENT);
        root.add(removeWorktrees);
        deleteBranches.setAlignmentX(Component.LEFT_ALIGNMENT);
        deleteBranches.setBorder(JBUI.Borders.emptyLeft(16));
        root.add(deleteBranches);

        removeWorktrees.addActionListener(event -> refresh());
        return root;
    }

    private static JBLabel sectionLabel(String text) {
        JBLabel label = new JBLabel(text);
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        label.setBorder(JBUI.Borders.emptyBottom(4));
        return label;
    }

    private static String rowText(String lead, String detail) {
        return "<html><b>" + lead + "</b> <span style=\"color:#787878\">" + detail + "</span></html>";
    }

    private static JBLabel hint(String text, int indent) {
        JBLabel label = new JBLabel(text);
        label.setForeground(UIUtil.getContextHelpForeground());
        label.setBorder(BorderFactory.createEmptyBorder(0, JBUI.scale(indent), 0, 0));
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }

    private void refresh() {
        deleteBranches.setEnabled(removeWorktrees.isSelected());
    }

    @Override
    public @Nullable JComponent getPreferredFocusedComponent() {
        return unitRows.isEmpty() ? orphanRows.stream().findFirst().map(Row::box).orElse(null) : unitRows.get(0).box();
    }

    /** The checked merged tasks; empty when the user unchecked every row. */
    List<Unit> selectedUnits() {
        return unitRows.stream().filter(Row::selected).map(Row::target).toList();
    }

    /** The checked orphans; empty when the user unchecked every row. */
    List<OrphanUnit> selectedOrphans() {
        return orphanRows.stream().filter(Row::selected).map(Row::target).toList();
    }

    boolean removeWorktrees() {
        return removeWorktrees.isSelected();
    }

    boolean deleteBranches() {
        return removeWorktrees.isSelected() && deleteBranches.isSelected();
    }
}
