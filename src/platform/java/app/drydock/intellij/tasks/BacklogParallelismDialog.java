package app.drydock.intellij.tasks;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.ValidationInfo;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.ui.FormBuilder;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComponent;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import java.text.ParseException;
import java.util.Optional;

/** One confirmation for the snapshot; escaping starts no implementation session. */
final class BacklogParallelismDialog extends DialogWrapper {
    static final int DEFAULT_PARALLELISM = 4;
    private static final int MAX_PARALLELISM = 16;
    private final JSpinner parallelism = new JSpinner(new SpinnerNumberModel(
            DEFAULT_PARALLELISM, 1, MAX_PARALLELISM, 1));
    private final int count;
    private final Optional<String> warning;

    BacklogParallelismDialog(Project project, String scope, int count, Optional<String> warning) {
        super(project, true);
        this.count = count;
        this.warning = warning;
        setTitle("Process Backlog — " + scope);
        setOKButtonText("Start Backlog");
        init();
    }

    int parallelism() { return (Integer) parallelism.getValue(); }

    @Override protected @Nullable JComponent createCenterPanel() {
        FormBuilder form = FormBuilder.createFormBuilder()
                .addComponent(new JBLabel(count + (count == 1 ? " triaged issue" : " triaged issues")
                        + " ready for implementation."))
                .addLabeledComponent("Parallel sessions:", parallelism)
                .addComponent(new JBLabel("Confirm Done on a session to start the next issue."));
        warning.ifPresent(text -> form.addComponent(new JBLabel(text)));
        return form.getPanel();
    }

    @Override protected @Nullable ValidationInfo doValidate() {
        return rejection(parallelism).map(message -> new ValidationInfo(message, parallelism)).orElse(null);
    }

    /** Why the spinner's typed value cannot be committed; a range rejection is a message, never an escape. */
    static Optional<String> rejection(JSpinner spinner) {
        try {
            spinner.commitEdit();
            return Optional.empty();
        } catch (ParseException | IllegalArgumentException e) {
            return Optional.of("Enter a whole number from 1 to " + MAX_PARALLELISM + ".");
        }
    }
}
