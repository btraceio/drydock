package app.drydock.intellij.review;

import app.drydock.intellij.review.ReviewProse.Block;
import app.drydock.intellij.review.ReviewProse.Kind;
import app.drydock.intellij.review.ReviewProse.Run;
import org.junit.jupiter.api.Test;

import javax.swing.JComponent;
import java.awt.EventQueue;
import java.lang.reflect.InvocationTargetException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reading text's markdown subset as a pure parse, and the component's
 * two contracts: its text is the words without the markup, and it wraps to
 * the width the measured wrapper gives it. Headless, on the EDT.
 */
class ReviewProseTest {

    @Test void softBreaksJoinAndABlankLineEndsTheParagraph() {
        List<Block> blocks = ReviewProse.parse("One line\nwrapped by hand.\n\nA second paragraph.");
        assertEquals(List.of(Kind.PARAGRAPH, Kind.PARAGRAPH), blocks.stream().map(Block::kind).toList());
        assertEquals("One line wrapped by hand.", blocks.get(0).text());
        assertEquals("A second paragraph.", blocks.get(1).text());
    }

    @Test void listsHeadingsAndFencesAreTheirOwnBlocks() {
        List<Block> blocks = ReviewProse.parse("""
                ## Why
                - first item
                  continued
                * second
                1. numbered
                ```java
                int a = 1;
                ```
                tail""");
        assertEquals(List.of(Kind.HEADING, Kind.BULLET, Kind.BULLET, Kind.NUMBERED, Kind.CODE, Kind.PARAGRAPH),
                blocks.stream().map(Block::kind).toList());
        assertEquals("Why", blocks.get(0).text());
        assertTrue(blocks.get(0).runs().stream().allMatch(Run::bold), "a heading is bold");
        assertEquals("•", blocks.get(1).marker());
        assertEquals("first item continued", blocks.get(1).text());
        assertEquals("1.", blocks.get(3).marker());
        assertEquals("int a = 1;", blocks.get(4).text());
        assertTrue(blocks.get(4).runs().getFirst().code());
    }

    @Test void inlineMarkupBecomesStyledRunsAndIdentifiersAreLeftAlone() {
        assertEquals(List.of(new Run("Call ", false, false, false), new Run("foo()", false, false, true),
                        new Run(" ", false, false, false), new Run("once", true, false, false),
                        new Run(", ", false, false, false), new Run("never", false, true, false),
                        new Run(" twice; see ", false, false, false), new Run("the spec", false, false, false),
                        new Run(".", false, false, false)),
                ReviewProse.inline("Call `foo()` **once**, *never* twice; see [the spec](https://example.test/s).",
                        false));
        assertEquals(List.of(new Run("a * b * c and snake_case_name", false, false, false)),
                ReviewProse.inline("a * b * c and snake_case_name", false));
    }

    @Test void theTextIsTheWordsWithoutTheMarkupAndWrapsInTheMeasuredPanel()
            throws InvocationTargetException, InterruptedException {
        EventQueue.invokeAndWait(() -> {
            ReviewProse prose = ReviewTypography.formatted(ReviewTypography.Role.READING);
            prose.setMarkdown("Uses `bar()`.\n\n- one\n- two");
            assertEquals("Uses bar().\n• one\n• two", prose.getText().replace("\r", ""));
            assertEquals("Uses `bar()`.\n\n- one\n- two", prose.markdown());

            prose.setMarkdown("word ".repeat(200));
            JComponent panel = ReviewTypography.measured(prose);
            panel.setSize(200, 2000);
            panel.doLayout();
            int narrow = prose.getHeight();
            panel.setSize(400, 2000);
            panel.doLayout();
            assertEquals(Math.min(ReviewTypography.measure(), 400), prose.getWidth());
            assertTrue(narrow > prose.getHeight(), "the narrower width wraps to more lines");
        });
    }
}
