package app.drydock.intellij.review;

import app.drydock.github.GitHubReviewRequest;
import app.drydock.github.GitHubReviewRequest.Event;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.SubmitPlan;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.util.text.HtmlChunk;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.EditorNotificationPanel;
import com.intellij.ui.InlineBanner;
import com.intellij.ui.JBColor;
import com.intellij.ui.SimpleColoredComponent;
import com.intellij.ui.SimpleTextAttributes;
import com.intellij.ui.TitledSeparator;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBRadioButton;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.panels.VerticalLayout;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JTextArea;
import javax.swing.Scrollable;
import javax.swing.event.DocumentEvent;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.Rectangle;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The pull request lane's submit dialog (spec §8), laid out in the order the
 * reviewer decides. Banners at the top say what stands in the way or is left
 * out (gh unusable, a moved head, the author's own pull request, findings
 * still to triage). The scrolling middle is what the review will post, one
 * titled group each: the inline comments, each a card with its place and an
 * editable body; the notes for lines GitHub has no position for; the
 * refusals and why, each with a box to post it in the review body instead.
 * The verdict and the summary stay fixed at the bottom, next to Submit, so
 * they are on screen however many comments there are: each verdict says
 * what it does, and the summary says whether the chosen verdict needs it.
 *
 * <p>Submit is named for the verdict, off while gh is unusable, and off
 * while the verdict needs a summary and there is none. It shows "Posting…"
 * and keeps the dialog open until the post answers: a posted review closes
 * it, a rejection stays in it as the error. EDT.</p>
 */
final class ReviewSubmitDialog extends DialogWrapper {

    static final String POSTING = "Posting…";
    static final String SUMMARY_NEEDED = "Required for this verdict";
    static final String SUMMARY_OPTIONAL = "Optional";
    static final String SUMMARY_PLACEHOLDER = "What should the author know?";
    static final String OWN_PULL_REQUEST = "This is your own pull request: GitHub accepts only a Comment review "
            + "from its author, so Approve and Request changes are off.";
    static final String NOT_ON_OWN = "Not available on your own pull request.";
    static final String NOTHING_TO_POST = "No comments are waiting to be posted: "
            + "the review will carry only your verdict and summary.";
    static final String COMMENTS_HINT = "Each is posted on its line. Edit the text to reword it for GitHub.";
    static final String BODY_NOTES_HINT = "GitHub has no diff line for these, so they go into the review's body.";
    static final String REFUSALS_HINT = "GitHub cannot place these on a line. Tick one to post it in the "
            + "review's body instead.";

    /**
     * Posts the review; completes with the error to show, empty when it was
     * posted. {@code overridden} are the refused findings the reviewer chose
     * to post in the review body anyway.
     */
    interface Post {
        CompletableFuture<Optional<String>> post(SubmitPlan plan, Map<ReviewAnnotation.Key, String> editedBodies,
                                                 Set<ReviewAnnotation.Key> overridden, Event event, String summary);
    }

    static final String POST_IN_BODY = "Post it in the review body instead";

    private final SubmitPlan plan;
    private final Post post;
    private final Optional<String> unavailable;
    private final Map<ReviewAnnotation.Key, JBTextArea> bodies = new LinkedHashMap<>();
    private final Map<ReviewAnnotation.Key, String> originals = new LinkedHashMap<>();
    private final Map<Event, JRadioButton> events = new EnumMap<>(Event.class);
    /** Each refusal's "post it in the body" box, in the plan's refusal order. */
    final Map<ReviewAnnotation.Key, JBCheckBox> overrides = new LinkedHashMap<>();
    final JBTextArea summary = new JBTextArea(4, 60);
    /** Beside the Summary label: whether the chosen verdict needs one. */
    final JBLabel summaryHint = new JBLabel();
    /** The post's failure (gh's message can be long), wrapped to the dialog's width; empty when there is none. */
    final JTextArea error = ReviewTypography.prose(ReviewTypography.Role.BODY);
    private final String note;
    private final long untriaged;
    /** Whether the gh user authored the PR: only COMMENT can be posted. */
    private final boolean ownPullRequest;
    private boolean posting;

    /**
     * @param unavailable why gh cannot post, when it cannot (Submit stays off)
     * @param note        the fresh-head note, empty when there is nothing to say
     * @param untriaged   the findings still to triage, which the review leaves out
     * @param ownPullRequest whether the gh user authored the PR, so only a Comment review can post
     */
    ReviewSubmitDialog(Project project, int pr, SubmitPlan plan, Optional<String> unavailable, String note,
                       long untriaged, boolean ownPullRequest, Post post) {
        super(project, true);
        this.ownPullRequest = ownPullRequest;
        this.plan = Objects.requireNonNull(plan, "plan");
        this.post = Objects.requireNonNull(post, "post");
        this.unavailable = Objects.requireNonNull(unavailable, "unavailable");
        this.note = Objects.requireNonNull(note, "note");
        this.untriaged = untriaged;
        setTitle("Submit Review on PR #" + pr);
        init();
        updateOk();
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(0, JBUI.scale(ReviewTypography.M)));
        root.add(banners(), BorderLayout.NORTH);
        root.add(posted(), BorderLayout.CENTER);
        root.add(decision(), BorderLayout.SOUTH);
        return root;
    }

    @Override
    public @Nullable JComponent getPreferredFocusedComponent() {
        return summary;
    }

    @Override
    protected @Nullable String getDimensionServiceKey() {
        return "Drydock.ReviewSubmitDialog";
    }

    // ---- what stands in the way ------------------------------------------------

    private JComponent banners() {
        JPanel banners = new JPanel(new VerticalLayout(JBUI.scale(ReviewTypography.S)));
        unavailable.ifPresent(reason -> banners.add(
                banner("gh cannot post: " + reason, EditorNotificationPanel.Status.Error)));
        if (!note.isEmpty()) {
            banners.add(banner(note, EditorNotificationPanel.Status.Warning));
        }
        if (untriaged > 0) {
            banners.add(banner(untriaged + (untriaged == 1 ? " finding is" : " findings are")
                    + " still to triage and not part of this review.", EditorNotificationPanel.Status.Warning));
        }
        if (ownPullRequest) {
            banners.add(banner(OWN_PULL_REQUEST, EditorNotificationPanel.Status.Info));
        }
        return banners;
    }

    private static JComponent banner(String text, EditorNotificationPanel.Status status) {
        return new InlineBanner(HtmlChunk.text(text).toString(), status).showCloseButton(false);
    }

    // ---- what will be posted ---------------------------------------------------

    private JComponent posted() {
        JPanel content = new WidthTrackingPanel();
        content.setLayout(new VerticalLayout(JBUI.scale(ReviewTypography.M)));
        content.setBorder(JBUI.Borders.emptyRight(ReviewTypography.M));
        if (!plan.comments().isEmpty()) {
            content.add(group(count(plan.comments().size(), "inline comment", "inline comments"), COMMENTS_HINT));
            for (int i = 0; i < plan.comments().size(); i++) {
                GitHubReviewRequest.Comment comment = plan.comments().get(i);
                ReviewAnnotation.Key key = plan.posting().get(i);
                JBTextArea body = editable(comment.body());
                bodies.put(key, body);
                originals.put(key, comment.body());
                content.add(card(location(comment.path(), Integer.toString(comment.anchor().line())), body));
            }
        }
        if (!plan.bodyNotes().isEmpty()) {
            content.add(group(count(plan.bodyNotes().size(), "note in the review body", "notes in the review body"),
                    BODY_NOTES_HINT));
            for (SubmitPlan.BodyNote noteLine : plan.bodyNotes()) {
                content.add(card(noteLine.wholePr() ? location(noteLine.location(), "")
                        : location(noteLine.file(), noteLine.lineLabel()), quoted(noteLine.body())));
            }
        }
        if (!plan.refusals().isEmpty()) {
            content.add(group(plan.refusals().size() + " not posted", REFUSALS_HINT));
            for (SubmitPlan.Refusal refusal : plan.refusals()) {
                // GitHub cannot anchor it on a line; the reviewer may still want its content in this review.
                JBCheckBox inBody = new JBCheckBox(POST_IN_BODY);
                overrides.put(refusal.key(), inBody);
                content.add(card(readOnly(refusal.reason(), ReviewTypography.Role.BODY), inBody));
            }
        }
        if (content.getComponentCount() == 0) {
            content.add(readOnly(NOTHING_TO_POST, ReviewTypography.Role.BODY_MUTED));
        }
        JBScrollPane scroll = new JBScrollPane(content) {
            /** As tall as its content up to a limit, so a review with nothing to list opens small. */
            @Override
            public Dimension getPreferredSize() {
                int height = content.getPreferredSize().height + JBUI.scale(ReviewTypography.M);
                return new Dimension(JBUI.scale(720), Math.max(JBUI.scale(48), Math.min(height, JBUI.scale(360))));
            }
        };
        scroll.setBorder(JBUI.Borders.empty());
        return scroll;
    }

    /** "3 inline comments" (pure). */
    static String count(int count, String one, String many) {
        return count + " " + (count == 1 ? one : many);
    }

    /** A group's title rule with one line under it saying what the group is and what can be done with it. */
    private static JComponent group(String title, String hint) {
        JPanel group = new JPanel(new VerticalLayout(JBUI.scale(ReviewTypography.XS)));
        group.setBorder(JBUI.Borders.emptyTop(ReviewTypography.S));
        group.add(new TitledSeparator(title));
        group.add(readOnly(hint, ReviewTypography.Role.META));
        return group;
    }

    /** One item of a group: its parts stacked, set in from the group's title. */
    private static JComponent card(JComponent... parts) {
        JPanel card = new JPanel(new VerticalLayout(JBUI.scale(ReviewTypography.S)));
        card.setBorder(JBUI.Borders.empty(ReviewTypography.S, ReviewTypography.L, ReviewTypography.S, 0));
        for (JComponent part : parts) {
            card.add(part);
        }
        return card;
    }

    /** Where a comment lands: the file's name in bold, its line, then its directory muted; the path as tooltip. */
    private static JComponent location(String path, String line) {
        int slash = path.lastIndexOf('/');
        SimpleColoredComponent location = new SimpleColoredComponent();
        location.setOpaque(false);
        location.setIpad(JBUI.emptyInsets());
        location.setIcon(AllIcons.General.Balloon);
        location.append(path.substring(slash + 1), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES);
        if (!line.isEmpty()) {
            location.append(":" + line, SimpleTextAttributes.REGULAR_ATTRIBUTES);
        }
        if (slash > 0) {
            location.append("   " + path.substring(0, slash), ReviewTypography.MUTED);
        }
        location.setToolTipText(path + (line.isEmpty() ? "" : ":" + line));
        return location;
    }

    /** A comment's body as a field: it can be reworded, and looks like it. */
    private static JBTextArea editable(String value) {
        JBTextArea area = new JBTextArea(value);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        ReviewTypography.applyFont(area, ReviewTypography.Role.BODY);
        area.setBorder(JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1),
                JBUI.Borders.empty(ReviewTypography.S + ReviewTypography.XS, ReviewTypography.M)));
        return area;
    }

    /** Fixed text under a rule on its left, as a quotation: it is posted as it stands. */
    private static JComponent quoted(String value) {
        JTextArea area = readOnly(value, ReviewTypography.Role.BODY);
        area.setBorder(JBUI.Borders.compound(JBUI.Borders.customLineLeft(JBColor.border()),
                JBUI.Borders.emptyLeft(ReviewTypography.M)));
        return area;
    }

    private static JTextArea readOnly(String value, ReviewTypography.Role role) {
        JTextArea area = ReviewTypography.prose(role);
        area.setText(value);
        return area;
    }

    // ---- the verdict and the summary -------------------------------------------

    private JComponent decision() {
        JPanel decision = new JPanel(new VerticalLayout(JBUI.scale(ReviewTypography.S)));
        decision.add(new TitledSeparator("Verdict"));
        ButtonGroup group = new ButtonGroup();
        for (Event event : Event.values()) {
            JBRadioButton button = new JBRadioButton(label(event));
            button.addActionListener(e -> updateOk());
            boolean off = ownPullRequest && event != Event.COMMENT;
            if (off) {
                button.setEnabled(false);
                button.setToolTipText(OWN_PULL_REQUEST);
            }
            group.add(button);
            events.put(event, button);
            decision.add(option(button, off ? NOT_ON_OWN : description(event)));
        }
        events.get(preselected(plan.preselected(), ownPullRequest)).setSelected(true);

        JBLabel summaryLabel = new JBLabel("Summary");
        summaryLabel.setLabelFor(summary);
        ReviewTypography.apply(summaryLabel, ReviewTypography.Role.CARD_TITLE);
        ReviewTypography.apply(summaryHint, ReviewTypography.Role.META);
        JPanel summaryHeader = new JPanel(new BorderLayout(JBUI.scale(ReviewTypography.M), 0));
        summaryHeader.setBorder(JBUI.Borders.emptyTop(ReviewTypography.M));
        summaryHeader.add(summaryLabel, BorderLayout.WEST);
        summaryHeader.add(summaryHint, BorderLayout.CENTER);
        decision.add(summaryHeader);
        summary.setLineWrap(true);
        summary.setWrapStyleWord(true);
        ReviewTypography.applyFont(summary, ReviewTypography.Role.BODY);
        summary.setBorder(JBUI.Borders.empty(ReviewTypography.S + ReviewTypography.XS, ReviewTypography.M));
        summary.getEmptyText().setText(SUMMARY_PLACEHOLDER);
        summary.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override
            protected void textChanged(@NotNull DocumentEvent e) {
                updateOk();
            }
        });
        decision.add(new JBScrollPane(summary));
        error.setForeground(UIUtil.getErrorForeground());
        error.setVisible(false);
        decision.add(error);
        return decision;
    }

    /** A verdict with what it does under it, set in to the radio's text. */
    private static JComponent option(JBRadioButton button, String detail) {
        JPanel option = new JPanel(new VerticalLayout(0));
        option.add(button);
        JBLabel hint = new JBLabel(detail);
        ReviewTypography.apply(hint, ReviewTypography.Role.META);
        // Raw pixels: the indent is measured from the already-scaled button.
        int textStart = button.getPreferredSize().width - button.getInsets().right
                - button.getFontMetrics(button.getFont()).stringWidth(button.getText());
        hint.setBorder(BorderFactory.createEmptyBorder(0, textStart, 0, 0));
        option.add(hint);
        return option;
    }

    /** The event selected when the dialog opens (pure): the plan's, but only COMMENT on the author's own PR. */
    static Event preselected(Event planned, boolean ownPullRequest) {
        return ownPullRequest ? Event.COMMENT : planned;
    }

    /** The event's label (pure). */
    static String label(Event event) {
        return switch (event) {
            case COMMENT -> "Comment";
            case APPROVE -> "Approve";
            case REQUEST_CHANGES -> "Request changes";
        };
    }

    /** What the event does on GitHub (pure). */
    static String description(Event event) {
        return switch (event) {
            case COMMENT -> "General feedback, without approving the changes or blocking the merge.";
            case APPROVE -> "The changes are good to merge.";
            case REQUEST_CHANGES -> "Something must be addressed before the merge.";
        };
    }

    /** Submit's text for the event (pure): the button says what pressing it does. */
    static String submitText(Event event) {
        return switch (event) {
            case COMMENT -> "Submit Comment";
            case APPROVE -> "Submit Approval";
            case REQUEST_CHANGES -> "Request Changes";
        };
    }

    Event selectedEvent() {
        return events.entrySet().stream().filter(entry -> entry.getValue().isSelected()).map(Map.Entry::getKey)
                .findFirst().orElse(plan.preselected());
    }

    /** The refused findings whose "post it in the body" box is ticked, in refusal order. */
    Set<ReviewAnnotation.Key> overridden() {
        Set<ReviewAnnotation.Key> ticked = new LinkedHashSet<>();
        overrides.forEach((key, box) -> {
            if (box.isSelected()) {
                ticked.add(key);
            }
        });
        return ticked;
    }

    /** The comments whose body the reviewer changed, with the new text. */
    Map<ReviewAnnotation.Key, String> editedBodies() {
        Map<ReviewAnnotation.Key, String> edited = new LinkedHashMap<>();
        bodies.forEach((key, area) -> {
            String text = area.getText().strip();
            if (!text.isEmpty() && !text.equals(originals.get(key).strip())) {
                edited.put(key, text);
            }
        });
        return edited;
    }

    /** Whether Submit can post now (EDT). */
    boolean canSubmit() {
        return !posting && unavailable.isEmpty() && !(ownPullRequest && selectedEvent() != Event.COMMENT)
                && !summaryMissing();
    }

    private boolean summaryMissing() {
        return SubmitPlan.needsSummary(selectedEvent()) && summary.getText().isBlank();
    }

    private void updateOk() {
        setOKActionEnabled(canSubmit());
        if (!posting) {
            setOKButtonText(submitText(selectedEvent()));
        }
        // Beside the field it is about, and not in the error's red: nothing has gone wrong yet.
        summaryHint.setText(summaryMissing() ? SUMMARY_NEEDED
                : SubmitPlan.needsSummary(selectedEvent()) ? "" : SUMMARY_OPTIONAL);
    }

    private void showError(String text) {
        error.setText(text);
        error.setVisible(!text.isEmpty());
        error.revalidate();
    }

    @Override
    protected void doOKAction() {
        if (!canSubmit()) {
            return;
        }
        posting = true;
        setOKButtonText(POSTING);
        // The post cannot be called back: a cancel now would close the dialog its outcome is shown in.
        getCancelAction().setEnabled(false);
        updateOk();
        showError("");
        post.post(plan, editedBodies(), overridden(), selectedEvent(), summary.getText().strip())
                .whenComplete((failure, thrown) ->
                EventQueue.invokeLater(() -> {
                    posting = false;
                    getCancelAction().setEnabled(true);
                    if (thrown == null && failure != null && failure.isEmpty()) {
                        close(OK_EXIT_CODE);
                        return;
                    }
                    showError(thrown != null ? "Could not post the review: " + ReviewTabProvider.rootMessage(thrown)
                            : failure == null ? "" : failure.orElse(""));
                    updateOk();
                }));
    }

    /** Whether Cancel is offered now: not while a post runs (EDT). */
    boolean cancelEnabled() {
        return getCancelAction().isEnabled();
    }

    /** Esc and the window's close stay inert while posting, like Cancel: the outcome is shown here. */
    @Override
    public void doCancelAction() {
        if (posting) {
            return;
        }
        super.doCancelAction();
    }

    /** The list of what is posted: as wide as the scroll pane, so its texts wrap instead of scrolling sideways. */
    private static final class WidthTrackingPanel extends JPanel implements Scrollable {
        @Override public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
            return JBUI.scale(16);
        }

        @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
            return Math.max(visible.height - JBUI.scale(16), JBUI.scale(16));
        }

        @Override public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    /** The comment bodies the dialog shows, in order: for the tests. */
    List<String> commentBodies() {
        return bodies.values().stream().map(JBTextArea::getText).toList();
    }
}
