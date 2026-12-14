package app.drydock.intellij.review;

import app.drydock.review.AnnotationStatus;
import app.drydock.review.ReviewAnnotation;
import app.drydock.review.Triage;

import com.intellij.collaboration.ui.codereview.CodeReviewChatItemUIUtil;
import com.intellij.collaboration.ui.codereview.CodeReviewChatItemUIUtil.ComponentType;
import com.intellij.collaboration.ui.util.CodeReviewColorUtil;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.util.IconLoader;
import com.intellij.openapi.util.text.HtmlBuilder;
import com.intellij.openapi.util.text.HtmlChunk;
import com.intellij.ui.AnimatedIcon;
import com.intellij.ui.JBColor;
import com.intellij.ui.RoundedLineBorder;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBFont;
import com.intellij.util.ui.HTMLEditorKitBuilder;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.SingleComponentCenteringLayout;
import com.intellij.util.ui.UIUtil;
import com.intellij.util.ui.WrapLayout;
import kotlin.Unit;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JEditorPane;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.event.ActionListener;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The Swing content of one finding's diff inlay (spec "Review surface and
 * diff inlays", AC1), drawn the way the IDE draws its own code-review
 * threads: a rounded bubble on the editor background, one chat item per
 * message — the severity icon where a comment shows its avatar, the author
 * and relative age as the header, state tags at the header's right — then
 * the comment box and the actions the finding's state allows. PROPOSED
 * offers the two ways to confirm — Confirm Post (a pull request review
 * only: the finding goes into the posted review) and Confirm Fix (the
 * session fixes it) — with Won't fix and Challenge; CONFIRMED and DISMISSED
 * keep the card, carry their state as a tag and expose Undo, and a SENT
 * finding says so instead of pretending a reply. The reviewer's own comment
 * is not a finding to triage: it offers the lane it is not in yet (Fix in
 * Session, or Post to PR in a pull request review) and Delete, and no reply
 * box; once it left (posted, handed to the session, or marked addressed by
 * the agent) it offers nothing.
 *
 * <p>Every piece is the platform's: {@link CodeReviewChatItemUIUtil} lays
 * out each item exactly as the bundled GitHub plugin lays out an inline
 * review comment, the text sits in the IDE's HTML editor kit (selectable,
 * word-wrapping, label font), the tags reuse the review state colours,
 * the actions are {@link ActionLink}s like a thread's Resolve, and the bubble
 * border is the review bubble's own named colour. Nothing here is a bare
 * Swing control with default fonts and borders.</p>
 *
 * <p><strong>Geometry is the owner's business.</strong> The card fills the
 * width its inlay container assigns (the editor's text width, minus the
 * indent border the host adds): every text block is a non-editable, wrapped,
 * selectable HTML pane whose preferred height is computed at the width it
 * will be laid out at, so nothing truncates and every word is selectable
 * for copy-paste. The width arrives through {@link #setWrapWidth(int)} (the
 * container, on attach and on every editor resize; the card's own
 * {@link #doLayout} re-applies it when the assigned width changes) — until
 * it is set the card reports an unwrapped preferred size, which is why the
 * container must apply the width before the inlay is measured.</p>
 *
 * <p>The card renders state and invokes the injected {@link Callbacks};
 * it never touches a store, a process or the filesystem, and it runs no work
 * of its own. A click or an Enter disables the controls and shows progress
 * <em>synchronously, before</em> the callback runs; the owner then reports
 * every completion — success, refusal or failure — with {@link #complete()},
 * which removes progress and restores the controls, while {@link #dispose()}
 * takes the card out of its inlay so a late completion changes nothing.
 * Construction and mutation assert the EDT, like every component the diff
 * owns.</p>
 */
public final class FindingInlayCard extends JPanel {

    /** What the card asks its owner to do; the card itself stays pure Swing. */
    public interface Callbacks {
        /** Confirm Post (a pull request review only): confirmed into the review's submission. */
        void confirmPost();

        /** Confirm Fix: confirmed for the session to fix, not for the pull request. */
        void confirmFix();

        /** Post to PR (the reviewer's own comment): confirmed into the review's submission, whatever its lane. */
        void post();

        void dismiss();

        /** Delete (the reviewer's own comment, not yet on the pull request): it leaves the store. */
        void delete();

        void undo();

        void comment(String text);

        /** Challenge: {@code text} is the reviewer's question, never blank. */
        void challenge(String text);
    }

    /** The links a card offers. */
    enum Action { CONFIRM_POST, CONFIRM_FIX, DISMISS, UNDO, CHALLENGE, MOVE_TO_POST, MOVE_TO_FIX, DELETE }

    static final String CONFIRM_POST = "Confirm Post";
    static final String CONFIRM_FIX = "Confirm Fix";
    static final String DISMISS = "Won't fix";
    static final String CHALLENGE = "Challenge";
    static final String UNDO = "Undo";
    static final String MOVE_TO_POST = "Post to PR";
    static final String MOVE_TO_FIX = "Fix in Session";
    static final String DELETE = "Delete";
    /** The state tags of a confirmed finding: which of the two lanes it waits in. */
    static final String TO_POST_TAG = "To post";
    static final String TO_FIX_TAG = "To fix";
    /** The tag of a finding that reached the pull request. */
    static final String POSTED_TAG = "Posted";

    /**
     * The links a card shows (pure). A proposed finding offers Confirm Fix,
     * Won't fix and Challenge, and in a pull request review Confirm Post
     * first; a decided one offers Undo. The reviewer's own comment is
     * {@linkplain #ownActions handled apart}.
     */
    static List<Action> actionsFor(ReviewAnnotation finding, boolean pullRequestReview) {
        if (isOwn(finding)) {
            return ownActions(finding, pullRequestReview);
        }
        if (finding.triage() != Triage.PROPOSED) {
            return List.of(Action.UNDO);
        }
        return pullRequestReview
                ? List.of(Action.CONFIRM_POST, Action.CONFIRM_FIX, Action.DISMISS, Action.CHALLENGE)
                : List.of(Action.CONFIRM_FIX, Action.DISMISS, Action.CHALLENGE);
    }

    /**
     * The reviewer's own comment's links (pure). It is born confirmed in its
     * lane, so it offers the other lane: Fix in Session for one waiting to be
     * posted, Post to PR for one waiting for the session (a pull request
     * review only), and both for one left proposed or dismissed by an earlier
     * Undo, each with Delete. A comment that left ({@link
     * ReviewTriageActions#isDraft}: posted, handed to the session, or marked
     * addressed) offers nothing: neither lane nor Delete can take it back.
     */
    private static List<Action> ownActions(ReviewAnnotation finding, boolean pullRequestReview) {
        if (!ReviewTriageActions.isDraft(finding)) {
            return List.of();
        }
        List<Action> links = new ArrayList<>();
        boolean confirmed = finding.triage() == Triage.CONFIRMED;
        boolean toPost = confirmed && pullRequestReview && finding.postToPr();
        boolean toFix = confirmed && !toPost;
        if (pullRequestReview && !toPost) {
            links.add(Action.MOVE_TO_POST);
        }
        if (!toFix) {
            links.add(Action.MOVE_TO_FIX);
        }
        links.add(Action.DELETE);
        return links;
    }

    /** Whether {@code finding} is the reviewer's own comment: authored by "You" (the store's convention). */
    static boolean isOwn(ReviewAnnotation finding) {
        return HUMAN_AUTHOR.equals(finding.author());
    }

    private static final String PROGRESS_TEXT = "Working…";
    private static final String COMMENT_HINT = "Add a comment… Enter to send";
    private static final String CHALLENGE_HINT = "Write your question here, then Challenge";
    /** The review bubble's corner radius — the platform's inlay panel uses the same. */
    private static final int BUBBLE_ARC = 10;
    /** The state tags' corner radius, a pill at the small font's height. */
    private static final int TAG_ARC = 8;
    /**
     * The review bubble's border: the platform's own named colour, with the
     * same fallbacks its (internal) inlay panel declares, read through the
     * public colour API.
     */
    private static final Color BUBBLE_BORDER = JBColor.namedColor("Review.ChatItem.BubblePanel.Border",
            JBColor.namedColor("EditorTabs.underTabsBorderColor", JBColor.border()));
    /** The compact item: the shape the GitHub plugin uses for inline diff comments. */
    private static final ComponentType ITEM = ComponentType.COMPACT;
    /** The reviewing agent's avatar — the plugin's own mark, like the tool window's. */
    private static final Icon AGENT_ICON = IconLoader.getIcon("/icons/drydock.svg", FindingInlayCard.class);
    /** The author name every human comment carries (the store's convention). */
    private static final String HUMAN_AUTHOR = "You";

    private final Clock clock;
    private final Callbacks callbacks;
    /** Every wrapped text pane currently shown, re-wrapped together when the width changes. */
    private final List<TextBlock> blocks = new ArrayList<>();
    private final JPanel items = new JPanel();
    private final JBTextField comment = new JBTextField();
    /** The links wrap onto further rows when the card is narrow, instead of being cut off. */
    private final JPanel actions = new JPanel(new WrapLayout(FlowLayout.LEADING, JBUI.scale(12), 0));
    private final JBLabel progress = new JBLabel(PROGRESS_TEXT, AnimatedIcon.Default.INSTANCE, SwingConstants.LEADING);
    /** Whether the review has a pull request to post to: Confirm Post is offered, and a confirmed finding says which lane it is in. */
    private boolean pullRequestReview;
    private Optional<String> driftHint;
    private ReviewAnnotation finding;
    private boolean busy;
    private boolean disposed;
    /** The content width the card wraps at; 0 until the container assigns one. */
    private int wrapWidth;

    // What the rendering said, kept as plain text for the tests' accessors.
    private String titleText = "";
    private String metaText = "";
    private final List<String> threadLines = new ArrayList<>();
    private final List<String> stateTags = new ArrayList<>();
    private TextBlock driftBlock;

    /** {@code driftHint} is present exactly when the placement fell back to the first hunk (T3). */
    public FindingInlayCard(ReviewAnnotation finding, Optional<String> driftHint,
                            Clock clock, Callbacks callbacks) {
        this.finding = Objects.requireNonNull(finding, "finding");
        this.driftHint = Objects.requireNonNull(driftHint, "driftHint");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        checkEdt();
        // The card restyles itself: updateUI re-renders the whole subtree, and
        // renderActions re-applies the one persistent typed component (progress),
        // so a surface's restyle walk must not descend into it.
        ReviewTypography.selfRestyling(this);
        setLayout(new BorderLayout());
        setOpaque(false);

        items.setLayout(new BoxLayout(items, BoxLayout.Y_AXIS));
        items.setOpaque(false);

        comment.getEmptyText().setText(COMMENT_HINT);
        comment.addActionListener(e -> submitComment());
        actions.setOpaque(false);
        ReviewTypography.apply(progress, ReviewTypography.Role.META);
        progress.setVisible(false);

        // The footer sits in the items' content column: indented past the
        // icon exactly as each item's text is, so the comment box and the
        // actions line up with the words above them.
        JPanel footer = new JPanel();
        footer.setLayout(new BoxLayout(footer, BoxLayout.Y_AXIS));
        footer.setOpaque(false);
        Insets padding = ITEM.getPaddingInsets();
        footer.setBorder(JBUI.Borders.empty(2, ITEM.getContentLeftShift(), padding.bottom, padding.right));
        comment.setAlignmentX(LEFT_ALIGNMENT);
        actions.setAlignmentX(LEFT_ALIGNMENT);
        actions.setBorder(JBUI.Borders.emptyTop(ReviewTypography.S));
        footer.add(comment);
        footer.add(actions);

        JPanel bubble = new JPanel();
        bubble.setLayout(new BoxLayout(bubble, BoxLayout.Y_AXIS));
        bubble.setOpaque(false);
        bubble.setBorder(BorderFactory.createCompoundBorder(
                new RoundedLineBorder(BUBBLE_BORDER, JBUI.scale(BUBBLE_ARC), 1),
                JBUI.Borders.empty(2, 0)));
        items.setAlignmentX(LEFT_ALIGNMENT);
        footer.setAlignmentX(LEFT_ALIGNMENT);
        bubble.add(items);
        bubble.add(footer);
        add(bubble, BorderLayout.CENTER);
        render();
    }

    /** Re-renders from the finding's new state: the store-listener rebuild path hands the card its next snapshot. */
    public void update(ReviewAnnotation next) {
        checkEdt();
        finding = Objects.requireNonNull(next, "next");
        render();
    }

    /** Removes progress and restores the controls: the owner calls this for every completion, refusal or failure. */
    public void complete() {
        checkEdt();
        if (disposed) {
            return;
        }
        busy = false;
        progress.setVisible(false);
        setControlsEnabled(true);
    }

    /** The card left its inlay: progress goes, the controls stay dead, and a late completion changes nothing. */
    public void dispose() {
        checkEdt();
        disposed = true;
        busy = false;
        progress.setVisible(false);
        setControlsEnabled(false);
    }

    /** Whether an action is in flight; tests and owners read this rather than the label. */
    public boolean isBusy() {
        return busy;
    }

    /**
     * Whether the review has a pull request to post to. With one, a proposed
     * finding also offers Confirm Post, and a confirmed finding's tag names
     * its lane ("To post" or "To fix"); without one every confirmed finding
     * is the session's to fix. Re-rendering keeps it.
     */
    public void setPullRequestReview(boolean pullRequestReview) {
        checkEdt();
        if (this.pullRequestReview == pullRequestReview) {
            return;
        }
        this.pullRequestReview = pullRequestReview;
        render();
    }

    /**
     * The content width the card wraps at — the inlay container calls this
     * when it attaches the card and whenever the editor's text width
     * changes. Zero or negative (no width yet, or a degenerate container)
     * leaves the blocks unwrapped.
     */
    public void setWrapWidth(int width) {
        checkEdt();
        Insets insets = getInsets();
        int content = width - insets.left - insets.right;
        if (content <= 0 || content == wrapWidth) {
            return;
        }
        wrapWidth = content;
        applyWrapWidth();
        revalidate();
    }

    @Override
    public void updateUI() {
        super.updateUI();
        // render() rebuilds every block with fresh fonts and colours; the
        // guard is JPanel's constructor call, before the fields exist.
        if (finding != null) {
            render();
        }
    }

    /** The card's own layout: a changed assigned width re-wraps the blocks at it. */
    @Override
    public void doLayout() {
        Insets insets = getInsets();
        int assigned = getWidth() - insets.left - insets.right;
        if (assigned > 0 && assigned != wrapWidth) {
            wrapWidth = assigned;
            applyWrapWidth();
        }
        super.doLayout();
    }

    /**
     * The preferred size at the assigned width: the blocks already carry
     * their wrapped heights ({@link #applyWrapWidth} sizes each at the
     * width it will get before its height is read), so the layout's own
     * answer is the height the container and the inlay must reserve; the
     * width is pinned to the assigned one so a long unwrapped line never
     * widens the inlay past the editor.
     */
    @Override
    public Dimension getPreferredSize() {
        Dimension natural = super.getPreferredSize();
        if (wrapWidth <= 0) {
            return natural;
        }
        Insets insets = getInsets();
        return new Dimension(wrapWidth + insets.left + insets.right, natural.height);
    }

    /** Re-sizes every text block at the width its content column gets, so its preferred height is the wrapped height. */
    private void applyWrapWidth() {
        int width = blockWidth();
        for (TextBlock block : blocks) {
            block.wrapAt(width);
        }
        // WrapLayout counts its rows against the panel's current width: a
        // panel not laid out yet would be measured as one row, cutting links.
        actions.setSize(width, actions.getHeight());
    }

    /**
     * The width a text block gets inside its chat item: the card's content
     * width minus the bubble's border, the item's icon column and padding —
     * capped at the platform's review text width, which keeps a finding
     * readable instead of stretching one line across a wide editor.
     */
    private int blockWidth() {
        if (wrapWidth <= 0) {
            return 0;
        }
        Insets padding = ITEM.getPaddingInsets();
        int column = wrapWidth - 2 - JBUI.scale(ITEM.getContentLeftShift() + padding.right);
        return Math.min(column, CodeReviewChatItemUIUtil.INSTANCE.getTEXT_CONTENT_WIDTH());
    }

    // Package-private views for the test: what the rendering said, without a component walk.

    boolean progressVisible() {
        return progress.isVisible();
    }

    boolean stateVisible() {
        return !stateTags.isEmpty();
    }

    /** The state tags as shown, left to right, joined with " · ". */
    String stateText() {
        return String.join(" · ", stateTags);
    }

    boolean driftShowing() {
        return driftBlock != null;
    }

    String driftText() {
        return driftHint.orElse("");
    }

    /** The finding's title as rendered (its display title). */
    String headerText() {
        return titleText;
    }

    /** The first item's header: author and relative age. */
    String metaText() {
        return metaText;
    }

    /** One entry per thread message, embedded newlines intact — the accessor's contract. */
    List<String> threadLines() {
        return List.copyOf(threadLines);
    }

    /** The text blocks' wrapped preferred heights, for the wrapping test. */
    List<Integer> blockHeights() {
        return blocks.stream().map(block -> block.pane.getPreferredSize().height).toList();
    }

    // ---- rendering ------------------------------------------------------------

    private void render() {
        blocks.clear();
        driftBlock = null;
        items.removeAll();
        renderTags();
        items.add(findingItem());
        List<ReviewAnnotation.Message> thread = finding.thread();
        for (int i = 1; i < thread.size(); i++) {
            items.add(replyItem(thread.get(i)));
        }
        renderThreadLines();
        renderActions();
        applyWrapWidth();
        items.revalidate();
        items.repaint();
    }

    /**
     * The opening item: the severity icon in the avatar slot, the reviewer
     * and age as the header with the state tags at its right, then the
     * title in bold, the finding's own words, and the drift hint when the
     * anchor fell out of the current diff.
     */
    private JComponent findingItem() {
        titleText = finding.displayTitle();
        metaText = finding.author() + " · " + age(finding.at());

        JPanel body = verticalBox();
        List<ReviewAnnotation.Message> thread = finding.thread();
        String opening = thread.isEmpty() ? "" : thread.get(0).text();
        if (finding.title().filter(text -> !text.isBlank()).isPresent()) {
            body.add(block(HtmlChunk.text(titleText).bold().toString()));
            if (!opening.isBlank()) {
                body.add(Box.createVerticalStrut(JBUI.scale(ReviewTypography.S)));
                body.add(block(paragraphs(opening)));
            }
        } else if (!opening.isBlank()) {
            body.add(block(paragraphs(opening)));
        } else {
            body.add(block(HtmlChunk.text(titleText).bold().toString()));
        }
        driftHint.ifPresent(hint -> {
            body.add(Box.createVerticalStrut(JBUI.scale(ReviewTypography.S)));
            driftBlock = block(HtmlChunk.text(hint).italic().toString());
            ReviewTypography.apply(driftBlock.pane, ReviewTypography.Role.BODY_MUTED);
            body.add(driftBlock);
        });

        // The tags ride in the header row itself: the chat item's own
        // header-actions slot is hover-only (edit/delete in a review thread),
        // and a finding's state must be readable without hovering.
        JComponent header = header(finding.author(), finding.at());
        // The severity word sits between the author and the age, coloured only
        // for the two severities a reviewer must act on (SeverityPresentation).
        JLabel severity = ReviewTypography.label(SeverityPresentation.label(finding.effectiveSeverity()),
                ReviewTypography.Role.META);
        severity.setForeground(SeverityPresentation.foreground(finding.effectiveSeverity()));
        header.add(severity, 1);
        for (String tag : stateTags) {
            header.add(tag(tag));
        }
        return item(SeverityPresentation.icon(finding.effectiveSeverity()),
                SeverityPresentation.label(finding.effectiveSeverity()), header, body);
    }

    /** A reply: the author's avatar (the human's, or the agent's), author and age, the words. */
    private JComponent replyItem(ReviewAnnotation.Message message) {
        Icon avatar = HUMAN_AUTHOR.equals(message.author()) ? AllIcons.General.User : AGENT_ICON;
        JPanel body = verticalBox();
        body.add(block(paragraphs(message.text())));
        return item(avatar, message.author(), header(message.author(), message.at()), body);
    }

    /** One chat item in the platform's compact review shape: icon column, header row, content below. */
    private JComponent item(Icon icon, String iconTooltip, JComponent header, JComponent content) {
        JComponent built = CodeReviewChatItemUIUtil.INSTANCE.build(ITEM, size -> icon, content, builder -> {
            builder.setIconTooltip(iconTooltip);
            builder.withHeader(header, null);
            return Unit.INSTANCE;
        });
        built.setAlignmentX(LEFT_ALIGNMENT);
        return built;
    }

    /**
     * The item header the way a review comment names itself: the author,
     * then the age in the context-help grey — a row the caller may extend
     * with state tags.
     */
    private JComponent header(String author, Instant at) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEADING, JBUI.scale(6), 0));
        row.setOpaque(false);
        JBLabel name = new JBLabel(author);
        ReviewTypography.apply(name, ReviewTypography.Role.BODY);
        JBLabel age = new JBLabel(age(at));
        ReviewTypography.apply(age, ReviewTypography.Role.META);
        row.add(name);
        row.add(age);
        return row;
    }

    /** The tag a finding about the whole change carries: it has no line to name. */
    static final String WHOLE_PR_TAG = "Whole PR";

    /** The state tags: what the human decided, and whether the finding already went to the agent. */
    private void renderTags() {
        stateTags.clear();
        if (finding.wholePr()) {
            stateTags.add(WHOLE_PR_TAG);
        }
        boolean posted = finding.github().isPresent();
        boolean sent = finding.status() == AnnotationStatus.SENT;
        if (finding.triage() == Triage.CONFIRMED && !posted && !sent) {
            // Still waiting in a lane: which one. Once it left, the lane is history.
            stateTags.add(pullRequestReview && finding.postToPr() ? TO_POST_TAG : TO_FIX_TAG);
        } else if (finding.triage() == Triage.DISMISSED) {
            stateTags.add(DISMISS);
        }
        if (posted) {
            stateTags.add(POSTED_TAG);
        } else if (sent) {
            stateTags.add("Sent");
        }
    }

    /** A review state tag: the small-font pill the IDE's review views use for "Pending", "Outdated" and the like. */
    private static JComponent tag(String text) {
        JBLabel label = new JBLabel(text);
        label.setFont(JBFont.small());
        label.setForeground(CodeReviewColorUtil.Review.INSTANCE.getStateForeground());
        label.setBorder(JBUI.Borders.empty(1, 6));
        Pill pill = new Pill();
        pill.setBackground(CodeReviewColorUtil.Review.INSTANCE.getStateBackground());
        pill.add(label);
        return pill;
    }

    /**
     * The tag's rounded background. The platform's own rounded panel
     * ({@code BackgroundRoundedPanel}) is internal API; this paints the same
     * shape: its background colour filled as a rounded rectangle.
     */
    private static final class Pill extends JPanel {
        Pill() {
            super(new SingleComponentCenteringLayout());
            setOpaque(false);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(getBackground());
                int arc = JBUI.scale(TAG_ARC);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), arc, arc);
            } finally {
                g2.dispose();
            }
        }
    }

    private void renderThreadLines() {
        threadLines.clear();
        for (ReviewAnnotation.Message message : finding.thread()) {
            threadLines.add(message.author() + " · " + age(message.at()) + ": " + message.text());
        }
    }

    private void renderActions() {
        actions.removeAll();
        for (Action action : actionsFor(finding, pullRequestReview)) {
            actions.add(switch (action) {
                case CONFIRM_POST -> link(CONFIRM_POST, callbacks::confirmPost, "The finding is valid: it is posted"
                        + " as a comment when this pull request review is submitted.");
                case CONFIRM_FIX -> link(CONFIRM_FIX, callbacks::confirmFix, "The finding is valid: the session"
                        + " fixes it with the next decisions hand-off. It is not posted to a pull request.");
                case DISMISS -> link(DISMISS, callbacks::dismiss, "The finding is dismissed: reported to the"
                        + " agent as a decision with the next hand-off, and left out of the review submission.");
                case UNDO -> link(UNDO, callbacks::undo, "Back to proposed.");
                case CHALLENGE -> challengeLink();
                case MOVE_TO_POST -> link(MOVE_TO_POST, callbacks::post, "Post this comment on the pull request"
                        + " when the review is submitted, instead of handing it to the session.");
                case MOVE_TO_FIX -> link(MOVE_TO_FIX, callbacks::confirmFix, "Hand this comment to the session"
                        + " with the next decisions hand-off. It is not posted to a pull request.");
                case DELETE -> link(DELETE, callbacks::delete, "Delete this comment. It was not posted.");
            });
        }
        // A reply box under the reviewer's own words only invites talking to oneself.
        comment.setVisible(!isOwn(finding));
        ReviewTypography.apply(progress, ReviewTypography.Role.META);
        actions.add(progress);
        setControlsEnabled(!busy && !disposed);
        actions.revalidate();
    }

    private ActionLink link(String text, Runnable onClick, String tooltip) {
        ActionLink link = link(text, onClick);
        link.setToolTipText(tooltip);
        return link;
    }

    /**
     * Challenge sends the comment field's text as the question. With the
     * field empty it asks for the question instead of sending nothing.
     */
    private ActionLink challengeLink() {
        ActionListener listener = e -> {
            String text = comment.getText().strip();
            if (text.isEmpty()) {
                comment.getEmptyText().setText(CHALLENGE_HINT);
                comment.requestFocusInWindow();
                return;
            }
            run(() -> callbacks.challenge(text));
        };
        ActionLink link = new ActionLink(CHALLENGE, listener);
        link.setToolTipText("Ask the agent about this finding: the comment above is sent to its session,"
                + " and the answer arrives in this thread.");
        return link;
    }

    private ActionLink link(String text, Runnable onClick) {
        // The Swing listener overload, named: the Kotlin-function overload makes a bare lambda ambiguous.
        ActionListener listener = e -> run(onClick);
        return new ActionLink(text, listener);
    }

    private void run(Runnable callback) {
        if (busy || disposed) {
            return;
        }
        busy = true;
        progress.setVisible(true);
        setControlsEnabled(false);
        try {
            callback.run();
        } catch (RuntimeException | Error e) {
            // A synchronous throw happens before any async owner exists to
            // call complete(), so the card restores itself here — exactly
            // like complete(), minus nothing — and then rethrows; the
            // exception is never swallowed.
            complete();
            throw e;
        }
    }

    private void submitComment() {
        String text = comment.getText().strip();
        if (text.isEmpty()) {
            return;
        }
        run(() -> callbacks.comment(text));
    }

    private void setControlsEnabled(boolean enabled) {
        for (Component child : actions.getComponents()) {
            if (child != progress) {
                child.setEnabled(enabled);
            }
        }
        comment.setEnabled(enabled);
    }

    private String age(Instant at) {
        return age(at, clock.instant());
    }

    /** Relative age against a given now, never negative. */
    static String age(Instant at, Instant now) {
        long seconds = Math.max(0, Duration.between(at, now).getSeconds());
        if (seconds < 60) {
            return "now";
        }
        if (seconds < 3600) {
            return (seconds / 60) + "m ago";
        }
        if (seconds < 86400) {
            return (seconds / 3600) + "h ago";
        }
        return (seconds / 86400) + "d ago";
    }

    private static void checkEdt() {
        if (!EventQueue.isDispatchThread()) {
            throw new IllegalStateException("FindingInlayCard must be constructed and mutated on the EDT");
        }
    }

    // ---- text ------------------------------------------------------------------

    /** Plain text as HTML: entities escaped, line breaks kept. */
    private static String paragraphs(String text) {
        HtmlBuilder html = new HtmlBuilder();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                html.append(HtmlChunk.br());
            }
            html.append(HtmlChunk.text(lines[i]));
        }
        return html.toString();
    }

    private TextBlock block(String html) {
        TextBlock block = new TextBlock(html);
        blocks.add(block);
        return block;
    }

    private static JPanel verticalBox() {
        JPanel box = new JPanel();
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        box.setOpaque(false);
        return box;
    }

    /**
     * One wrapped, selectable, non-editable text block: a {@link JEditorPane}
     * on the IDE's HTML editor kit ({@link HTMLEditorKitBuilder}: the IDE's
     * stylesheet, word-wrapping views, label font), transparent, selectable
     * but not editable, so the reviewer can select and copy the finding's
     * words, never change them — the same recipe the collaboration tools'
     * own HTML pane follows, built here because that pane needs a running
     * application and the card is also constructed headless in tests. The
     * preferred height is the height of the text wrapped at the assigned
     * width ({@link #wrapAt}): sized at that width, measured, then pinned.
     */
    private static final class TextBlock extends JPanel {

        private final JEditorPane pane;
        /** The width the pane was last measured at; the layout re-measures when reality differs. */
        private int measuredWidth;

        private TextBlock(String html) {
            super(new BorderLayout());
            setOpaque(false);
            setAlignmentX(LEFT_ALIGNMENT);
            pane = new JEditorPane();
            pane.setEditorKit(new HTMLEditorKitBuilder().withWordWrapViewFactory().build());
            pane.setEditable(false);
            pane.setOpaque(false);
            pane.setMargin(JBUI.emptyInsets());
            pane.setFont(JBFont.label());
            pane.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
            pane.putClientProperty("caretWidth", 0);
            pane.setText(HtmlChunk.raw(html).wrapWith(HtmlChunk.body()).wrapWith(HtmlChunk.html()).toString());
            pane.setCaretPosition(0);
            add(pane, BorderLayout.CENTER);
        }

        /**
         * The layout's actual width wins over the card's estimate: the chat
         * item's chrome and the container's scrollbar are not the card's to
         * predict exactly, and a pane measured one pixel too wide wraps to
         * one more line than it was given room for — the last line clipped.
         * Re-measuring here pins the right height; the pane's revalidate
         * then reaches the container's scroll pane, which lays out again.
         */
        @Override
        public void doLayout() {
            int width = getWidth();
            if (width > 0 && width != measuredWidth) {
                wrapAt(width);
            }
            super.doLayout();
        }

        /** Re-sizes the pane at {@code width} so its preferred height is the wrapped height. */
        void wrapAt(int width) {
            if (width <= 0) {
                return;
            }
            measuredWidth = width;
            Dimension before = pane.isPreferredSizeSet() ? pane.getPreferredSize() : null;
            pane.setPreferredSize(null); // measure the text, never a previous pin
            pane.setSize(width, Integer.MAX_VALUE);
            Dimension wrapped = new Dimension(width, pane.getPreferredSize().height);
            pane.setPreferredSize(wrapped);
            if (!wrapped.equals(before)) {
                forgetCachedSizesAbove();
            }
        }

        /**
         * A re-wrap changes this block's height, and every layout above it
         * has to hear of it. The pane's own revalidate does not carry that
         * far when the re-wrap happens inside a layout pass: an ancestor
         * that is being validated is not valid yet, so the invalidation
         * stops below it and its layout keeps the sizes it cached for the
         * old height (BoxLayout caches them). The card then reported the
         * height of the old wrap and squeezed this block to it -- the last
         * line cut off. Invalidating each ancestor directly drops those
         * caches whatever its state; the walk ends at the card's container,
         * whose size check then re-measures the inlay.
         */
        private void forgetCachedSizesAbove() {
            for (Container ancestor = getParent(); ancestor != null; ancestor = ancestor.getParent()) {
                ancestor.invalidate();
                if (ancestor instanceof FindingInlayContainer) {
                    return;
                }
                if (ancestor instanceof FindingInlayCard && !(ancestor.getParent() instanceof FindingInlayContainer)) {
                    return; // a card outside an inlay (the finish screen): its own host lays it out
                }
            }
        }
    }
}
