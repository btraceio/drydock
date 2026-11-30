package app.drydock.intellij.tasks;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import java.text.ParseException;
import java.util.Optional;

/** The parallelism field's validation: every rejected edit is a message, never an escaping exception. */
public class BacklogParallelismDialogPlatformTest extends BasePlatformTestCase {

    public void testACommittableValueIsAccepted() {
        assertEquals(Optional.empty(), BacklogParallelismDialog.rejection(spinner(null)));
    }

    public void testAnUnparseableValueIsAValidationMessage() {
        Optional<String> rejection = BacklogParallelismDialog.rejection(spinner(new ParseException("x", 0)));
        assertTrue(rejection.orElseThrow().contains("whole number from 1 to"));
    }

    public void testARangeRejectionIsAValidationMessageNotAnEscape() {
        Optional<String> rejection = BacklogParallelismDialog.rejection(
                spinner(new IllegalArgumentException("out of range")));
        assertTrue(rejection.orElseThrow().contains("whole number from 1 to"));
    }

    private static JSpinner spinner(Exception commitFailure) {
        return new JSpinner(new SpinnerNumberModel(4, 1, 16, 1)) {
            @Override
            public void commitEdit() throws ParseException {
                if (commitFailure instanceof ParseException parse) {
                    throw parse;
                }
                if (commitFailure instanceof RuntimeException runtime) {
                    throw runtime;
                }
            }
        };
    }
}
