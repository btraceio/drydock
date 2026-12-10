package app.drydock.intellij.review;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;

import javax.swing.JTextPane;
import javax.swing.text.BadLocationException;
import javax.swing.text.MutableAttributeSet;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.Color;
import java.awt.Font;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The workbench's reading text: an agent's intent, a section's narrative, a
 * pull request's description. The agents write these as light markdown, and
 * a plain text area showed the markup raw, in one unbroken block at the
 * label's leading. This renders the subset they actually use — paragraphs,
 * bullet and numbered lists, headings, fenced code, and inline
 * {@code `code`}, {@code **bold**}, {@code *italic*} and
 * {@code [links](…)} — as styled text with reading leading and paragraph
 * spacing. No HTML: the text stays selectable, wraps at the width it is
 * given (so {@link ReviewTypography#measured} can size it), and
 * {@link #getText()} is the words without the markup.
 *
 * <p>The base font and colour are the component's own, so
 * {@link ReviewTypography#apply} and {@link ReviewTypography#restyle} style
 * it like any other typed component: setting either re-renders. EDT.</p>
 */
final class ReviewProse extends JTextPane {

    /** Extra leading, as a fraction of the line height. */
    static final float LINE_SPACING = 0.22f;

    /** What a block of the text is. */
    enum Kind { PARAGRAPH, HEADING, BULLET, NUMBERED, CODE }

    /** One block: its kind, its list marker ("•", "2."; empty otherwise) and its inline runs. */
    record Block(Kind kind, String marker, List<Run> runs) {
        Block {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(marker, "marker");
            runs = List.copyOf(runs);
        }

        /** The block's words, markup gone. */
        String text() {
            StringBuilder text = new StringBuilder();
            runs.forEach(run -> text.append(run.text()));
            return text.toString();
        }
    }

    /** A stretch of one block in one style. */
    record Run(String text, boolean bold, boolean italic, boolean code) {
    }

    private static final Pattern BULLET = Pattern.compile("^\\s*[-*•]\\s+(.*)$");
    private static final Pattern NUMBERED = Pattern.compile("^\\s*(\\d{1,3})[.)]\\s+(.*)$");
    private static final Pattern HEADING = Pattern.compile("^\\s*#{1,6}\\s+(.*?)\\s*#*\\s*$");
    private static final Pattern FENCE = Pattern.compile("^\\s*(```|~~~).*$");
    /** Inline markup: `code`, **bold**, *italic* (not around spaces), [text](target). */
    private static final Pattern INLINE = Pattern.compile(
            "`([^`\\n]+)`|\\*\\*(\\S(?:.*?\\S)?)\\*\\*|(?<![\\w*])\\*(\\S(?:[^*]*?\\S)?)\\*(?![\\w*])"
                    + "|\\[([^\\]\\n]+)]\\([^)\\s]+\\)");

    private String markdown = "";
    /** False until the constructor is done: the look-and-feel sets the font before the fields exist. */
    private final boolean built;

    ReviewProse() {
        setEditable(false);
        setOpaque(false);
        setBorder(JBUI.Borders.empty());
        setMargin(JBUI.emptyInsets());
        putClientProperty("caretWidth", 0);
        built = true;
    }

    /** Shows {@code text}, read as light markdown. */
    void setMarkdown(@NotNull String text) {
        markdown = Objects.requireNonNull(text, "text");
        render();
    }

    /** The text as given, markup included. */
    String markdown() {
        return markdown;
    }

    @Override
    public void setFont(Font font) {
        super.setFont(font);
        if (built) {
            render();
        }
    }

    @Override
    public void setForeground(Color colour) {
        super.setForeground(colour);
        if (built) {
            render();
        }
    }

    /**
     * {@code text}'s blocks (pure). A blank line ends a paragraph; the lines
     * of one paragraph or list item join with a space, as markdown's soft
     * breaks do. A fenced block keeps its lines.
     */
    static List<Block> parse(String text) {
        List<Block> blocks = new ArrayList<>();
        StringBuilder open = new StringBuilder();
        Kind openKind = null;
        String openMarker = "";
        boolean fenced = false;
        for (String line : text.strip().split("\\R", -1)) {
            if (FENCE.matcher(line).matches()) {
                openKind = flush(blocks, openKind, openMarker, open);
                fenced = !fenced;
                continue;
            }
            if (fenced) {
                blocks.add(new Block(Kind.CODE, "", List.of(new Run(line, false, false, true))));
                continue;
            }
            Matcher bullet = BULLET.matcher(line);
            Matcher numbered = NUMBERED.matcher(line);
            Matcher heading = HEADING.matcher(line);
            if (line.isBlank()) {
                openKind = flush(blocks, openKind, openMarker, open);
            } else if (heading.matches()) {
                flush(blocks, openKind, openMarker, open);
                open.append(heading.group(1));
                openKind = flush(blocks, Kind.HEADING, "", open);
            } else if (bullet.matches()) {
                flush(blocks, openKind, openMarker, open);
                openKind = Kind.BULLET;
                openMarker = "•";
                open.append(bullet.group(1).strip());
            } else if (numbered.matches()) {
                flush(blocks, openKind, openMarker, open);
                openKind = Kind.NUMBERED;
                openMarker = numbered.group(1) + ".";
                open.append(numbered.group(2).strip());
            } else {
                if (openKind == null) {
                    openKind = Kind.PARAGRAPH;
                    openMarker = "";
                } else {
                    open.append(' ');
                }
                open.append(line.strip());
            }
        }
        flush(blocks, openKind, openMarker, open);
        return blocks;
    }

    /** Ends the open block, if any; always returns null, the "nothing open" kind. */
    private static Kind flush(List<Block> blocks, Kind kind, String marker, StringBuilder open) {
        if (kind != null && !open.isEmpty()) {
            boolean heading = kind == Kind.HEADING;
            blocks.add(new Block(kind, heading || kind == Kind.PARAGRAPH ? "" : marker,
                    inline(open.toString(), heading)));
        }
        open.setLength(0);
        return null;
    }

    /** {@code text}'s inline runs (pure); {@code bold} makes every run bold, for a heading. */
    static List<Run> inline(String text, boolean bold) {
        List<Run> runs = new ArrayList<>();
        Matcher matcher = INLINE.matcher(text);
        int at = 0;
        while (matcher.find()) {
            if (matcher.start() > at) {
                runs.add(new Run(text.substring(at, matcher.start()), bold, false, false));
            }
            if (matcher.group(1) != null) {
                runs.add(new Run(matcher.group(1), bold, false, true));
            } else if (matcher.group(2) != null) {
                runs.add(new Run(matcher.group(2), true, false, false));
            } else if (matcher.group(3) != null) {
                runs.add(new Run(matcher.group(3), bold, true, false));
            } else {
                runs.add(new Run(matcher.group(4), bold, false, false));
            }
            at = matcher.end();
        }
        if (at < text.length()) {
            runs.add(new Run(text.substring(at), bold, false, false));
        }
        return runs;
    }

    private void render() {
        Font font = getFont();
        Color colour = getForeground();
        if (font == null) {
            return;
        }
        StyledDocument document = getStyledDocument();
        try {
            document.remove(0, document.getLength());
            List<Block> blocks = parse(markdown);
            for (int i = 0; i < blocks.size(); i++) {
                Block block = blocks.get(i);
                Block previous = i == 0 ? null : blocks.get(i - 1);
                int start = document.getLength();
                if (!block.marker().isEmpty()) {
                    document.insertString(document.getLength(), block.marker() + " ", character(font, colour,
                            new Run("", false, false, false)));
                }
                for (Run run : block.runs()) {
                    document.insertString(document.getLength(), run.text(), character(font, colour, run));
                }
                if (i < blocks.size() - 1) {
                    document.insertString(document.getLength(), "\n", character(font, colour,
                            new Run("", false, false, false)));
                }
                document.setParagraphAttributes(start, document.getLength() - start,
                        paragraph(font, block, previous), true);
            }
        } catch (BadLocationException e) {
            throw new IllegalStateException(e); // offsets are the document's own length
        }
        setCaretPosition(0);
        revalidate();
        repaint();
    }

    private static MutableAttributeSet character(Font font, Color colour, Run run) {
        MutableAttributeSet attributes = new SimpleAttributeSet();
        StyleConstants.setFontFamily(attributes, run.code() ? codeFamily(font) : font.getFamily());
        StyleConstants.setFontSize(attributes, font.getSize());
        StyleConstants.setBold(attributes, run.bold() || font.isBold());
        StyleConstants.setItalic(attributes, run.italic());
        if (colour != null) {
            StyleConstants.setForeground(attributes, colour);
        }
        return attributes;
    }

    /** The editor's font family for code; the JVM's monospace where there is no application (headless tests). */
    private static String codeFamily(Font font) {
        if (ApplicationManager.getApplication() == null) {
            return Font.MONOSPACED;
        }
        return EditorColorsManager.getInstance().getGlobalScheme().getFont(EditorFontType.PLAIN).getFamily();
    }

    private MutableAttributeSet paragraph(Font font, Block block, Block previous) {
        MutableAttributeSet attributes = new SimpleAttributeSet();
        boolean code = block.kind() == Kind.CODE;
        StyleConstants.setLineSpacing(attributes, code ? 0f : LINE_SPACING);
        float indent = 0;
        if (!block.marker().isEmpty()) {
            // A hanging indent: the marker in the margin, the wrapped lines under the item's first word.
            indent = getFontMetrics(font).stringWidth(block.marker() + " ");
            StyleConstants.setFirstLineIndent(attributes, -indent);
        } else if (code) {
            indent = JBUI.scale(ReviewTypography.M);
        }
        StyleConstants.setLeftIndent(attributes, indent);
        StyleConstants.setSpaceAbove(attributes, spaceAbove(font, block, previous));
        return attributes;
    }

    /** The gap over a block: none at the top or inside a code block, a tight one between list items, else most of a line. */
    private static float spaceAbove(Font font, Block block, Block previous) {
        if (previous == null || (block.kind() == Kind.CODE && previous.kind() == Kind.CODE)) {
            return 0f;
        }
        boolean list = block.kind() == Kind.BULLET || block.kind() == Kind.NUMBERED;
        boolean afterList = previous.kind() == Kind.BULLET || previous.kind() == Kind.NUMBERED;
        return font.getSize2D() * (list && afterList ? 0.25f : 0.65f);
    }
}
