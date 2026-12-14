package app.drydock.intellij.review;

import app.drydock.git.DiffService;
import app.drydock.intellij.review.workbench.model.FlowModel;
import app.drydock.intellij.review.workbench.model.OutboxModel;
import app.drydock.intellij.review.workbench.model.SectionsModel;
import app.drydock.intellij.review.workbench.model.WorkbenchState;
import app.drydock.review.ReviewAnnotation;
import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.impl.DiffRequestProcessor;
import com.intellij.diff.impl.DiffRequestProcessorListener;
import com.intellij.diff.impl.DiffSettingsHolder;
import com.intellij.diff.requests.DiffRequest;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.diff.tools.fragmented.UnifiedDiffTool;
import com.intellij.diff.tools.util.base.TextDiffSettingsHolder;
import com.intellij.diff.util.DiffUserDataKeysEx;
import com.intellij.diff.util.Side;
import com.intellij.icons.AllIcons;
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CustomShortcutSet;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.JBColor;
import com.intellij.ui.OnePixelSplitter;
import com.intellij.ui.SimpleColoredComponent;
import com.intellij.ui.SimpleTextAttributes;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.panels.HorizontalLayout;
import com.intellij.ui.components.panels.VerticalLayout;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import org.jetbrains.annotations.NotNull;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.ScrollPaneConstants;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.text.JTextComponent;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.KeyboardFocusManager;
import java.awt.Rectangle;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * The flow review's centre (design A): one hunk at a time. A bar names the
 * hunk's file and lines, its place in the queue, and offers Back / Next and
 * Open in Editor. The hunk's own diff fills the rest. It is a diff
 * processor on {@link #FLOW_PLACE}, whose settings fold the unchanged code
 * around the hunk, and its viewers are decorated like a section card's
 * ({@link Actions#decorator}). Below the diff are the comment composer and
 * the footer: Previous (K) and Next (J) side by side, Comment (C), Flag (F). After the last
 * hunk the centre shows the finish screen: its counts, Approve (an
 * approved verdict for every seen hunk not approved yet), and in a pull
 * request review Review &amp; Post…. EDT.
 */
final class ReviewWorkbenchFlowView extends JPanel implements Disposable {

    static final String FLOW_PLACE = "DrydockReviewFlow";
    /**
     * The unchanged lines shown around a change: git's own review context, so the whole hunk the
     * agent was shown stays unfolded. A finding may sit on any of its context rows, and an inlay
     * inside a collapsed fold is not painted.
     */
    static final int CONTEXT_RANGE = DiffService.REVIEW_CONTEXT_LINES;
    static final String NEXT = "Next Hunk";
    static final String FINISH = "Finish";
    static final String COMMENT = "Comment";
    static final String FLAG = "Flag";
    static final String UNFLAG = "Unflag";
    static final String BACK = "Previous Hunk";
    static final String MOVING_ON = "Moving on marks this hunk seen";
    static final String OPEN_IN_EDITOR = "Open in Editor";
    static final String FLAGGED = "Flagged";
    static final String LOADING = "Loading the diff…";
    static final String CHANGED_SINCE = "This file changed since the review was read: refresh the review.";
    static final String NOTHING = "Nothing to review.";
    static final String ADD_AND_NEXT = "Add to Outbox & Next";
    /** A pull request review's two lanes: the default button posts, the other hands the comment to the session. */
    static final String POST_AND_NEXT = "Post to PR & Next";
    static final String FIX_AND_NEXT = "Fix in Session & Next";
    static final String CANCEL = "Cancel";
    static final String SAVING = "Saving…";
    static final String FINISH_TITLE = "Finish the review";
    static final String APPROVE = "Approve";
    static final String APPROVING = "Approving…";
    static final String NOTHING_TO_APPROVE = "Every seen hunk is approved.";
    static final String REVIEW_AND_POST = "Review & Post…";
    static final String CHECKING = "Checking GitHub…";
    static final String BACK_TO_DIFF = "Back to Diff";
    static final String GO_TO_FIRST = "Go to first";
    static final String SENDING = "Sending…";
    private static final String DIFF_CARD = "diff";
    private static final String FINISH_CARD = "finish";
    private static final String TOOLBAR_PLACE = "DrydockReviewFlow";

    /** What the centre asks of the live review. */
    interface Actions {
        /**
         * The diff of {@code path} that shows only its hunk {@code hunkIndex} as a change, scrolled to
         * {@code scrollKey}; empty when the file changed since the diff. Any thread.
         */
        CompletableFuture<Optional<ReviewDiffRequests.RequestContext>> hunkContext(String path, int hunkIndex,
                                                                                 String scrollKey);

        /** Decorates the hunk's viewers with its finding cards, marks and gutter "+" until {@code lifetime} ends. EDT. */
        Consumer<FrameDiffTool.DiffViewer> decorator(String path, int hunkIndex, Disposable lifetime);

        /**
         * Stores the reviewer's comment on the hunk's changed lines, for the pull request when
         * {@code toPr} and for the session otherwise; completes with a refusal, empty when stored.
         */
        CompletableFuture<Optional<String>> comment(FlowModel.Hunk hunk, String text, boolean toPr);

        /** Opens the pull request's submit dialog; completes with the message to show when none opens. */
        CompletableFuture<Optional<String>> submitReview();

        /** Sends the session lane to the bound session; completes with the message to show. */
        CompletableFuture<Optional<String>> sendToSession();

        /**
         * Records the reviewer's approval of the hunks with {@code digests};
         * completes with the refusal to show, empty when the verdicts are written.
         */
        CompletableFuture<Optional<String>> approve(List<String> digests);

        /**
         * The card of a finding about the whole change, with the triage actions of a hunk's
         * finding card; empty when the host draws none. EDT.
         */
        default Optional<JComponent> findingCard(ReviewAnnotation finding) {
            return Optional.empty();
        }
    }

    private final Project project;
    private final ReviewWorkbenchFlow flow;
    private final Actions actions;
    private final CardLayout cards = new CardLayout();
    private final JPanel body = new JPanel(cards);
    final SimpleColoredComponent title = new SimpleColoredComponent();
    final JBLabel flaggedChip = new JBLabel(FLAGGED, AllIcons.Nodes.Bookmark, SwingConstants.LEFT);
    final JBLabel position = new JBLabel();
    private final JPanel holder = new JPanel(new BorderLayout());
    /** The tour step the shown hunk is listed under: its number, title and narrative. */
    final JPanel steps = new WidthTrackingPanel();
    /** {@link #steps}, scrolling when the narrative is taller than the share {@link #stepsSplitter} gives it. */
    private final JBScrollPane stepsScroll = new JBScrollPane(steps);
    /** The writeup | diff divider's proportion, per user. */
    static final String STEPS_KEY = "drydock.review.flow.steps";
    /**
     * The step's writeup over the hunk's diff, with a divider the reviewer drags: a fixed height
     * either crowded the diff or cut a long narrative, and which is worse depends on the step.
     * With no writeup to show, the diff takes the whole height and the divider goes.
     */
    final OnePixelSplitter stepsSplitter = new OnePixelSplitter(true, STEPS_KEY, 0.25f);
    private final JBLabel placeholder = new JBLabel(LOADING, SwingConstants.CENTER);
    final JButton next = new JButton(NEXT);
    final JButton comment = new JButton(COMMENT, AllIcons.General.Balloon);
    final JButton flag = new JButton(FLAG, AllIcons.Nodes.Bookmark);
    final JButton back = new JButton(BACK);
    final JBLabel notice = new JBLabel();
    private final JPanel composer = new JPanel(new BorderLayout(0, JBUI.scale(6)));
    private final JBLabel composerLabel = new JBLabel();
    /**
     * Whether the open composer offers the PR lane: read once when it opens,
     * so the lane a button sends to is always the lane its label names, even
     * if the review's state changes while the reviewer types.
     */
    private boolean composerPr;
    final JBTextArea draft = new JBTextArea(3, 40);
    /** The default button: Add to Outbox &amp; Next, or Post to PR &amp; Next in a pull request review. */
    final JButton addAndNext = new JButton(ADD_AND_NEXT);
    /** Fix in Session &amp; Next, shown in a pull request review only. */
    final JButton fixAndNext = new JButton(FIX_AND_NEXT);
    private final JBLabel seenStat = new JBLabel();
    private final JBLabel postStat = new JBLabel();
    private final JBLabel flaggedStat = new JBLabel();
    private final JPanel unseenRow = new JPanel(new FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0));
    private final JBLabel unseenText = new JBLabel();
    final JButton approve = new JButton(APPROVE);
    final JButton reviewAndPost = new JButton(REVIEW_AND_POST);
    final JButton sendToSession = new JButton();
    final JBLabel finishNotice = new JBLabel();
    /**
     * The findings about the whole change, on the finish screen: they have no line of a diff to
     * sit under, so this is where they are read and decided before the review is posted or sent.
     */
    final JPanel wholeChange = new JPanel(new VerticalLayout(JBUI.scale(ReviewTypography.M)));
    /** The findings {@link #wholeChange} shows; null before the first render. */
    private List<ReviewAnnotation> shownWholeChange;
    private final ActionToolbar toolbar;
    /** The hunk the diff panel shows or loads: key and digest, so a changed hunk reloads. */
    private String shownHunk;
    /**
     * The flow state the shown hunk's load was asked under, when that load
     * failed or found the file changed since; a newer state retries it.
     */
    private WorkbenchState failedIn;
    private Disposable lifetime;
    /** The step {@link #steps} shows; null before the first render. */
    private Optional<SectionsModel.Section> shownStep;
    private ReviewDiffRequests.RequestContext loaded;
    private boolean saving;
    private boolean posting;
    private boolean sending;
    private boolean approving;
    /** The digests the last Approve asked for, until the state that follows the write says which it took. */
    private List<String> approvalAsked = List.of();
    /** The state Approve was pressed under: only a newer one can show the write's outcome. */
    private WorkbenchState approvalAskedIn;

    ReviewWorkbenchFlowView(Project project, ReviewWorkbenchFlow flow, Actions actions) {
        super(new BorderLayout());
        this.project = Objects.requireNonNull(project, "project");
        this.flow = Objects.requireNonNull(flow, "flow");
        this.actions = Objects.requireNonNull(actions, "actions");
        preferUnifiedOnce(FLOW_PLACE);
        TextDiffSettingsHolder.TextDiffSettings settings = TextDiffSettingsHolder.TextDiffSettings.getSettings(FLOW_PLACE);
        settings.setExpandByDefault(false);
        settings.setContextRange(CONTEXT_RANGE);

        // The bar: dir/ in muted type, the file name bold, the line span muted.
        title.setOpaque(false);
        title.setIpad(JBUI.emptyInsets());
        ReviewTypography.apply(position, ReviewTypography.Role.META);
        ReviewTypography.apply(flaggedChip, ReviewTypography.Role.META);
        DefaultActionGroup navigation = new DefaultActionGroup(
                new Step(false), new Step(true), new OpenInEditor());
        toolbar = ActionManager.getInstance().createActionToolbar(TOOLBAR_PLACE, navigation, true);
        toolbar.setTargetComponent(this);
        toolbar.getComponent().setOpaque(false);
        JPanel west = new JPanel(new HorizontalLayout(JBUI.scale(10)));
        west.setOpaque(false);
        west.add(title);
        west.add(flaggedChip);
        JPanel east = new JPanel(new HorizontalLayout(JBUI.scale(4)));
        east.setOpaque(false);
        east.add(position);
        east.add(toolbar.getComponent());
        JPanel bar = new JPanel(new BorderLayout());
        bar.setBorder(JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(4, 16, 4, 8)));
        bar.add(west, BorderLayout.WEST);
        bar.add(east, BorderLayout.EAST);

        ReviewTypography.apply(placeholder, ReviewTypography.Role.META);
        holder.add(placeholder, BorderLayout.CENTER);

        composerLabel.setForeground(UIUtil.getContextHelpForeground());
        draft.setLineWrap(true);
        draft.setWrapStyleWord(true);
        draft.getEmptyText().setText("What should change?");
        JButton cancel = new JButton(CANCEL);
        cancel.addActionListener(e -> closeComposer());
        addAndNext.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true);
        addAndNext.addActionListener(e -> submitComment(composerPr));
        fixAndNext.setToolTipText("Hand the comment to the session with the next decisions hand-off;"
                + " it is not posted to the pull request");
        fixAndNext.addActionListener(e -> submitComment(false));
        fixAndNext.setVisible(false);
        JPanel composerButtons = new JPanel(new FlowLayout(FlowLayout.RIGHT, JBUI.scale(8), 0));
        composerButtons.setOpaque(false);
        composerButtons.add(cancel);
        composerButtons.add(fixAndNext);
        composerButtons.add(addAndNext);
        composer.setBorder(JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()),
                JBUI.Borders.empty(10, 16)));
        composer.add(composerLabel, BorderLayout.NORTH);
        composer.add(new JBScrollPane(draft), BorderLayout.CENTER);
        composer.add(composerButtons, BorderLayout.SOUTH);
        composer.setVisible(false);

        next.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true);
        next.setToolTipText("Mark this hunk seen and show the next one (J)");
        comment.setToolTipText("Comment on this hunk's changed lines (C)");
        flag.setToolTipText("Flag this hunk to come back to (F)");
        back.setToolTipText("Mark this hunk seen and show the previous one (K)");
        next.addActionListener(e -> flow.next());
        comment.addActionListener(e -> openComposer());
        flag.addActionListener(e -> flow.toggleFlag());
        back.addActionListener(e -> flow.back());
        // The hint sits between the buttons and takes only the space left over:
        // in a narrow centre it shortens to an ellipsis instead of covering a button.
        JBLabel hint = new JBLabel(MOVING_ON, SwingConstants.RIGHT);
        ReviewTypography.apply(hint, ReviewTypography.Role.META);
        hint.setMinimumSize(new Dimension(0, 0));
        ReviewTypography.apply(notice, ReviewTypography.Role.META);
        JPanel left = new JPanel(new HorizontalLayout(JBUI.scale(8)));
        left.setOpaque(false);
        // Previous beside Next: the two ways through the queue sit together, in reading order.
        left.add(back);
        left.add(next);
        left.add(comment);
        left.add(flag);
        left.add(notice);
        JPanel footer = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        footer.setBorder(JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()),
                JBUI.Borders.empty(8, 16)));
        footer.add(left, BorderLayout.WEST);
        footer.add(hint, BorderLayout.CENTER);
        JPanel south = new JPanel(new BorderLayout());
        south.add(composer, BorderLayout.NORTH);
        south.add(footer, BorderLayout.SOUTH);

        steps.setBorder(JBUI.Borders.empty(ReviewTypography.L, ReviewTypography.XL, ReviewTypography.XL,
                ReviewTypography.XL));
        stepsScroll.setBorder(JBUI.Borders.empty());
        stepsScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        stepsScroll.setVisible(false);
        JPanel north = new JPanel(new BorderLayout());
        north.add(bar, BorderLayout.NORTH);
        stepsSplitter.setFirstComponent(stepsScroll);
        stepsSplitter.setSecondComponent(holder);
        JPanel diff = new JPanel(new BorderLayout());
        diff.add(north, BorderLayout.NORTH);
        diff.add(stepsSplitter, BorderLayout.CENTER);
        diff.add(south, BorderLayout.SOUTH);
        body.add(diff, DIFF_CARD);
        body.add(buildFinish(), FINISH_CARD);
        add(body, BorderLayout.CENTER);

        flow.addListener(this::render);
        render();
    }

    private JComponent buildFinish() {
        JBLabel heading = new JBLabel(FINISH_TITLE);
        ReviewTypography.apply(heading, ReviewTypography.Role.PAGE_TITLE);
        JPanel stats = new JPanel(new GridLayout(1, 3, JBUI.scale(8), 0));
        stats.setOpaque(false);
        stats.add(stat(seenStat, "hunks seen"));
        stats.add(stat(postStat, "comments to post"));
        stats.add(stat(flaggedStat, "flagged"));
        ReviewTypography.apply(unseenText, ReviewTypography.Role.META);
        unseenRow.setOpaque(false);
        unseenRow.add(unseenText);
        unseenRow.add(new ActionLink(GO_TO_FIRST, (ActionListener) e -> flow.backToDiff()));
        approve.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true);
        approve.addActionListener(e -> approveSeen());
        reviewAndPost.addActionListener(e -> post());
        sendToSession.addActionListener(e -> send());
        JButton backToDiff = new JButton(BACK_TO_DIFF);
        backToDiff.addActionListener(e -> flow.back());
        JPanel buttons = new JPanel(new HorizontalLayout(JBUI.scale(8)));
        buttons.setOpaque(false);
        buttons.add(approve);
        buttons.add(reviewAndPost);
        buttons.add(sendToSession);
        buttons.add(backToDiff);
        ReviewTypography.apply(finishNotice, ReviewTypography.Role.META);

        JPanel column = new JPanel();
        column.setLayout(new BoxLayout(column, BoxLayout.Y_AXIS));
        column.setOpaque(false);
        wholeChange.setOpaque(false);
        for (JComponent part : new JComponent[] {heading, stats, unseenRow, buttons, finishNotice, wholeChange}) {
            part.setAlignmentX(Component.LEFT_ALIGNMENT);
            column.add(part);
            column.add(Box.createVerticalStrut(JBUI.scale(16)));
        }
        JPanel centred = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, JBUI.scale(48)));
        centred.add(column);
        return new JBScrollPane(centred);
    }

    /** A finish-screen tile: a large number over its caption. */
    private static JComponent stat(JBLabel number, String caption) {
        ReviewTypography.apply(number, ReviewTypography.Role.PAGE_TITLE);
        JBLabel label = new JBLabel(caption);
        ReviewTypography.apply(label, ReviewTypography.Role.META);
        JPanel tile = new JPanel(new BorderLayout(0, JBUI.scale(2)));
        tile.setOpaque(false);
        tile.setBorder(JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1),
                JBUI.Borders.empty(12)));
        tile.add(number, BorderLayout.NORTH);
        tile.add(label, BorderLayout.SOUTH);
        return tile;
    }

    /**
     * Binds J, K, C and F under {@code root} until {@code parent} ends. A
     * key is left to the component while a text field or area has the focus,
     * so typing a comment never moves through the review.
     */
    void installShortcuts(JComponent root, Disposable parent) {
        bind(KeyEvent.VK_J, flow::next, root, parent);
        bind(KeyEvent.VK_K, flow::back, root, parent);
        bind(KeyEvent.VK_C, this::openComposer, root, parent);
        bind(KeyEvent.VK_F, flow::toggleFlag, root, parent);
    }

    private static void bind(int key, Runnable run, JComponent root, Disposable parent) {
        DumbAwareAction action = new DumbAwareAction() {
            @Override
            public void actionPerformed(@NotNull AnActionEvent e) {
                run.run();
            }

            @Override
            public void update(@NotNull AnActionEvent e) {
                Component focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
                e.getPresentation().setEnabled(!(focused instanceof JTextComponent text && text.isEditable()));
            }

            @Override
            public @NotNull ActionUpdateThread getActionUpdateThread() {
                return ActionUpdateThread.EDT;
            }
        };
        action.registerCustomShortcutSet(new CustomShortcutSet(KeyStroke.getKeyStroke(key, 0)), root, parent);
    }

    /** Shows the flow's current hunk or its finish screen. */
    void render() {
        requireEdt();
        if (flow.finishing()) {
            renderFinish();
            cards.show(body, FINISH_CARD);
            return;
        }
        cards.show(body, DIFF_CARD);
        FlowModel.Queue queue = flow.queue();
        Optional<FlowModel.Hunk> hunk = flow.current();
        title.clear();
        if (hunk.isEmpty()) {
            title.append(NOTHING, ReviewTypography.MUTED);
            position.setText("");
            flaggedChip.setVisible(false);
            setFooterEnabled(false);
            renderStep(Optional.empty());
            showPanel(null);
            // The first render starts with nothing shown, which showPanel treats as already shown:
            // clear the initial "Loading the diff…" here, or it stays under "Nothing to review.".
            placeholder.setText("");
            return;
        }
        FlowModel.Hunk current = hunk.get();
        title.append(current.directory(), ReviewTypography.MUTED);
        title.append(current.fileName(), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES);
        if (!current.lines().isEmpty()) {
            title.append("  " + current.lines(), ReviewTypography.MUTED);
        }
        title.setToolTipText(current.file());
        flaggedChip.setVisible(flow.currentFlagged());
        int at = queue.indexOf(current.key());
        position.setText("Hunk " + (at + 1) + " of " + queue.order().size());
        setFooterEnabled(true);
        next.setText(at + 1 == queue.order().size() ? FINISH : NEXT);
        back.setEnabled(at > 0);
        flag.setText(flow.currentFlagged() ? UNFLAG : FLAG);
        composerLabel.setText("Comment on " + current.fileName() + " · " + current.lines());
        WorkbenchState state = flow.state();
        renderStep(state == null ? Optional.empty() : stepOf(state.sections(), current.key()));
        showPanel(current);
        toolbar.updateActionsAsync();
    }

    /**
     * The tour step whose writeup the hunk with {@code hunkKey} shows (pure): the first step in tour
     * order that reaches it, which is the one the queue lists the hunk under. A hunk several steps
     * reach showed every one of their narratives, the earlier ones first, and the current step's
     * was pushed out of sight. Empty for a step with no narrative, and for computed sections, which
     * have none.
     */
    static Optional<SectionsModel.Section> stepOf(SectionsModel.Snapshot sections, String hunkKey) {
        if (sections.source() != SectionsModel.Source.TOUR) {
            return Optional.empty();
        }
        return sections.sections().stream()
                .filter(section -> section.hunks().stream().anyMatch(card -> card.hunkId().equals(hunkKey)))
                .findFirst()
                .filter(section -> !section.narrative().isBlank());
    }

    /** Shows {@code step}'s number, title and narrative above the diff; hidden when there is none. */
    private void renderStep(Optional<SectionsModel.Section> step) {
        if (step.equals(shownStep)) {
            return; // the same step: rebuilding would throw away the reader's scroll position
        }
        shownStep = step;
        steps.removeAll();
        step.ifPresent(shown -> {
            // The section's title is the centre's page title; its number sits before it, muted.
            SimpleColoredComponent heading = new SimpleColoredComponent();
            heading.setOpaque(false);
            heading.setIpad(JBUI.emptyInsets());
            heading.setFont(ReviewTypography.font(ReviewTypography.Role.PAGE_NUMBER));
            heading.append("§" + shown.number() + "  ", ReviewTypography.MUTED);
            heading.append(shown.title(), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES);
            heading.setToolTipText(shown.title());
            ReviewProse narrative = ReviewTypography.formatted(ReviewTypography.Role.READING);
            narrative.setMarkdown(shown.narrative());
            JPanel block = new JPanel(new VerticalLayout(JBUI.scale(ReviewTypography.M)));
            block.setOpaque(false);
            block.add(heading);
            // The full width of the centre: capped at the reading measure, a narrative on a wide
            // screen broke every 80 characters beside an empty half pane, and the breaks read as the
            // author's. Only the narrative's own blank lines separate its parts (ReviewProse).
            block.add(ReviewTypography.fullWidth(narrative));
            steps.add(block);
        });
        stepsScroll.setVisible(step.isPresent());
        stepsScroll.getVerticalScrollBar().setValue(0);
        stepsSplitter.revalidate();
        stepsSplitter.repaint();
    }

    private void setFooterEnabled(boolean enabled) {
        next.setEnabled(enabled);
        comment.setEnabled(enabled);
        flag.setEnabled(enabled);
        back.setEnabled(enabled);
    }

    private void renderFinish() {
        FlowModel.Queue queue = flow.queue();
        WorkbenchState state = flow.state();
        OutboxModel.Snapshot outbox = state == null ? OutboxModel.Snapshot.EMPTY : state.outbox();
        int seen = queue.seenCount(flow.seen());
        int total = queue.order().size();
        seenStat.setText(seen + "/" + total);
        postStat.setText(Integer.toString(outbox.waitingForPr()));
        flaggedStat.setText(Integer.toString(queue.flaggedCount(flow.flagged())));
        int unseen = total - seen;
        unseenText.setText(unseen + (unseen == 1 ? " hunk" : " hunks") + " not seen yet.");
        unseenRow.setVisible(unseen > 0);
        settleApproval();
        int toApprove = queue.toApprove(flow.seen()).size();
        approve.setText(approving ? APPROVING : approveLabel(toApprove));
        approve.setEnabled(!approving && toApprove > 0);
        approve.setToolTipText(toApprove == 0 ? NOTHING_TO_APPROVE
                : "Record your approval of the hunks you have seen; posts nothing to GitHub");
        reviewAndPost.setVisible(outbox.prMode());
        reviewAndPost.setText(posting ? CHECKING : REVIEW_AND_POST);
        reviewAndPost.setEnabled(!posting);
        int toSend = outbox.toFix().size() + outbox.dismissed();
        sendToSession.setText(sending ? SENDING : "Send " + toSend + " to Session");
        sendToSession.setVisible(outbox.sessionBound());
        sendToSession.setEnabled(!sending && outbox.pending());
        renderWholeChange(state == null ? List.of() : state.wholeChange());
    }

    static final String WHOLE_CHANGE = "About the whole change";

    /**
     * The whole-change findings' cards, rebuilt only when the findings differ: a rebuild on
     * every state would take the comment a reviewer is typing into one of them.
     */
    private void renderWholeChange(List<ReviewAnnotation> findings) {
        if (findings.equals(shownWholeChange)) {
            return;
        }
        shownWholeChange = findings;
        disposeWholeChange();
        if (!findings.isEmpty()) {
            wholeChange.add(ReviewTypography.label(WHOLE_CHANGE, ReviewTypography.Role.EYEBROW));
        }
        for (ReviewAnnotation finding : findings) {
            actions.findingCard(finding).ifPresent(card -> {
                if (card instanceof FindingInlayCard findingCard) {
                    // No editor gives this card its width: the reading measure, as the queue's prose.
                    findingCard.setWrapWidth(ReviewTypography.measure() + JBUI.scale(64));
                }
                wholeChange.add(card);
            });
        }
        wholeChange.setVisible(!findings.isEmpty());
        wholeChange.revalidate();
        wholeChange.repaint();
    }

    /** Disposes the whole-change cards, so a completion that arrives late changes nothing. */
    private void disposeWholeChange() {
        for (Component card : wholeChange.getComponents()) {
            if (card instanceof JComponent component) {
                ReviewDiffInlays.disposeCard(component);
            }
        }
        wholeChange.removeAll();
    }

    /**
     * Builds the diff panel for {@code hunk}, unless it already shows or
     * loads it; null shows nothing. A load that failed, or found the file
     * changed since, is asked again once the flow has a newer state (the
     * review's reload brings one), never on a mere re-render.
     */
    private void showPanel(FlowModel.Hunk hunk) {
        // A finding asked for from the queue scrolls the hunk to its line: a new ask is a new load.
        Optional<String> reveal = hunk == null ? Optional.empty() : flow.revealKey();
        String identity = hunk == null ? null : hunk.key() + "|" + hunk.digest()
                + reveal.map(key -> "|" + key + "#" + flow.reveals()).orElse("");
        WorkbenchState state = flow.state();
        if (Objects.equals(identity, shownHunk) && (failedIn == null || failedIn == state)) {
            return;
        }
        endPanel();
        shownHunk = identity;
        failedIn = null;
        if (hunk == null) {
            placeholder.setText("");
            return;
        }
        placeholder.setText(LOADING);
        actions.hunkContext(hunk.file(), hunk.index(), reveal.orElse(hunk.scrollKey()))
                .whenComplete((context, error) -> onEdt(() -> create(identity, hunk, state, context, error)));
    }

    private void create(String identity, FlowModel.Hunk hunk, WorkbenchState askedIn,
                        Optional<ReviewDiffRequests.RequestContext> context, Throwable error) {
        if (!Objects.equals(identity, shownHunk) || lifetime != null) {
            return; // moved on while loading
        }
        if (error != null || context == null || context.isEmpty()) {
            placeholder.setText(error != null ? "The diff could not be read: " + ReviewTabProvider.rootMessage(error)
                    : CHANGED_SINCE);
            failedIn = askedIn;
            if (flow.state() != askedIn) {
                showPanel(hunk); // a newer state arrived while loading: ask under it
            }
            return;
        }
        failedIn = null;
        loaded = context.get();
        lifetime = Disposer.newDisposable(this, "review flow hunk " + hunk.key());
        SimpleDiffRequest request = ReviewDiffRequests.toRequest(project, lifetime, loaded);
        // The bar names the file; the editors' revision titles would repeat it.
        request.putUserData(DiffUserDataKeysEx.EDITORS_HIDE_TITLE, Boolean.TRUE);
        FlowProcessor processor = new FlowProcessor(project, request);
        Disposer.register(lifetime, processor);
        // Registered after the processor, so it is disposed first: the decorations leave
        // while the editors they sit in still exist.
        Consumer<FrameDiffTool.DiffViewer> decorate = actions.decorator(hunk.file(), hunk.index(), lifetime);
        processor.addListener(new DiffRequestProcessorListener() {
            @Override public void onViewerChanged() {
                var viewer = processor.getActiveViewer();
                decorate.accept(viewer);
                // Attaching is idempotent per viewer: a viewer that already has its history keeps it.
                ReviewAskSelection.attachHistory(project, viewer, request);
            }
        }, lifetime);
        processor.updateRequest();
        holder.removeAll();
        holder.add(processor.getComponent(), BorderLayout.CENTER);
        holder.revalidate();
        holder.repaint();
    }

    private void endPanel() {
        loaded = null;
        if (lifetime == null) {
            return;
        }
        Disposable ending = lifetime;
        lifetime = null;
        holder.removeAll();
        holder.add(placeholder, BorderLayout.CENTER);
        holder.revalidate();
        holder.repaint();
        Disposer.dispose(ending);
    }

    void openComposer() {
        requireEdt();
        if (flow.finishing() || flow.current().isEmpty()) {
            return;
        }
        if (composer.isVisible()) {
            // Already open (perhaps saving): keep its lane and labels.
            draft.requestFocusInWindow();
            return;
        }
        // The lane buttons follow the review's shape as it is when the composer opens.
        composerPr = prReview();
        addAndNext.setText(addLabel(composerPr));
        addAndNext.setToolTipText(composerPr
                ? "Post the comment on the pull request when the review is submitted" : null);
        fixAndNext.setVisible(composerPr);
        composer.setVisible(true);
        revalidate();
        draft.requestFocusInWindow();
    }

    /** The composer's buttons back to their labels and enabled, after a save on any path. */
    private void endSaving() {
        saving = false;
        addAndNext.setText(addLabel(composerPr));
        fixAndNext.setText(FIX_AND_NEXT);
        addAndNext.setEnabled(true);
        fixAndNext.setEnabled(true);
    }

    /** Whether the review has a pull request to post to: the composer then offers both lanes. */
    private boolean prReview() {
        WorkbenchState state = flow.state();
        return state != null && state.outbox().prMode();
    }

    /** The default button's label (pure): Post to PR &amp; Next in a pull request review, Add to Outbox &amp; Next otherwise. */
    static String addLabel(boolean prReview) {
        return prReview ? POST_AND_NEXT : ADD_AND_NEXT;
    }

    private void closeComposer() {
        draft.setText("");
        composer.setVisible(false);
        revalidate();
    }

    private void submitComment(boolean toPr) {
        Optional<FlowModel.Hunk> hunk = flow.current();
        String text = draft.getText().strip();
        if (saving || hunk.isEmpty() || text.isEmpty()) {
            return;
        }
        saving = true;
        JButton clicked = toPr || !composerPr ? addAndNext : fixAndNext;
        clicked.setText(SAVING);
        addAndNext.setEnabled(false);
        fixAndNext.setEnabled(false);
        notice.setText("");
        CompletableFuture<Optional<String>> stored;
        try {
            stored = actions.comment(hunk.get(), text, toPr);
        } catch (RuntimeException e) {
            // Scheduling itself was refused (the executor is gone): no future will ever report it.
            endSaving();
            notice.setText("The comment was not saved: " + ReviewTabProvider.rootMessage(e));
            return;
        }
        stored.whenComplete((refusal, error) -> onEdt(() -> {
            endSaving();
            if (error != null) {
                notice.setText("The comment was not saved: " + ReviewTabProvider.rootMessage(error));
            } else if (refusal.isPresent()) {
                notice.setText(refusal.get());
            } else {
                closeComposer();
                flow.next();
            }
        }));
    }

    /** Approve's label (pure): "Approve 3 Seen Hunks", "Approve 1 Seen Hunk", or "Approve" with none to approve. */
    static String approveLabel(int count) {
        return count == 0 ? APPROVE : APPROVE + " " + count + (count == 1 ? " Seen Hunk" : " Seen Hunks");
    }

    /**
     * Records the approval of every seen hunk no approved verdict covers yet.
     * The written verdicts reach the queue with the next state, which counts
     * them as reviewed; a refusal (a blocking finding on one of the hunks,
     * code that changed since) shows in the notice line.
     */
    private void approveSeen() {
        List<String> digests = flow.queue().toApprove(flow.seen());
        if (approving || digests.isEmpty()) {
            return;
        }
        approving = true;
        approvalAsked = List.of();
        WorkbenchState askedIn = flow.state();
        finishNotice.setText("");
        renderFinish();
        actions.approve(digests).whenComplete((refusal, error) -> onEdt(() -> {
            approving = false;
            if (error != null) {
                finishNotice.setText("Approving failed: " + ReviewTabProvider.rootMessage(error));
            } else if (refusal != null && refusal.isPresent()) {
                finishNotice.setText(refusal.get());
            } else {
                // Written, but not every digest need have been taken: the state that follows says.
                finishNotice.setText("");
                approvalAsked = digests;
                approvalAskedIn = askedIn;
            }
            renderFinish();
        }));
    }

    /**
     * Reports what the last Approve came to, once a state newer than the one
     * it was pressed under has arrived. The write skips a hunk whose code
     * changed since the review was read, and dates its verdicts against the
     * base as it is now, which a base that moved since the last reload makes
     * stale at once: either way the hunk is still to approve, and saying
     * "Approved" over a button that still offers it explains nothing.
     */
    private void settleApproval() {
        if (approvalAsked.isEmpty() || flow.state() == approvalAskedIn) {
            return;
        }
        List<String> asked = approvalAsked;
        approvalAsked = List.of();
        approvalAskedIn = null;
        int left = (int) flow.queue().toApprove(flow.seen()).stream().filter(asked::contains).count();
        finishNotice.setText(approvalNotice(asked.size() - left, left));
    }

    /** The notice after an Approve (pure): how many hunks it took, and why the rest are still to approve. */
    static String approvalNotice(int approved, int left) {
        String done = approved == 0 ? "" : "Approved " + approved + (approved == 1 ? " hunk." : " hunks.");
        if (left == 0) {
            return done;
        }
        return (done.isEmpty() ? "" : done + " ") + left + (left == 1 ? " hunk was" : " hunks were")
                + " not approved: the code or the review's base changed since this review was read. "
                + "Refresh the review, then approve again.";
    }

    private void post() {
        if (posting) {
            return;
        }
        posting = true;
        finishNotice.setText("");
        renderFinish();
        actions.submitReview().whenComplete((message, error) -> onEdt(() -> {
            posting = false;
            finishNotice.setText(error != null ? "Could not open the review: " + ReviewTabProvider.rootMessage(error)
                    : message == null ? "" : message.orElse(""));
            renderFinish();
        }));
    }

    private void send() {
        if (sending) {
            return;
        }
        sending = true;
        finishNotice.setText("");
        renderFinish();
        actions.sendToSession().whenComplete((message, error) -> onEdt(() -> {
            sending = false;
            finishNotice.setText(error != null ? "Sending failed: " + ReviewTabProvider.rootMessage(error)
                    : message == null ? "" : message.orElse(""));
            renderFinish();
        }));
    }

    /** Opens the shown hunk's file at its first new line, in the project's own editor. */
    private void openInEditor() {
        ReviewDiffRequests.RequestContext context = loaded;
        Optional<FlowModel.Hunk> hunk = flow.current();
        if (context == null || context.worktreeFile().isEmpty() || hunk.isEmpty()) {
            return;
        }
        Path path = context.worktreeFile().get();
        VirtualFile file = LocalFileSystem.getInstance().findFileByNioFile(path);
        if (file != null) {
            new OpenFileDescriptor(project, file, Math.max(0, firstNewLine(hunk.get()) - 1), 0).navigate(true);
        }
    }

    /**
     * The hunk's first line in the new file, 1-based (pure): its scroll
     * key's, else the lowest new row's, else 1. A key that is not a line
     * key ({@link ReviewDiffRequests#scrollTarget}) is skipped.
     */
    static int firstNewLine(FlowModel.Hunk hunk) {
        int scroll = newLine(hunk.scrollKey());
        if (scroll > 0) {
            return scroll;
        }
        int lowest = Integer.MAX_VALUE;
        for (String key : hunk.rowKeys()) {
            int line = newLine(key);
            if (line > 0 && line < lowest) {
                lowest = line;
            }
        }
        return lowest == Integer.MAX_VALUE ? 1 : lowest;
    }

    /** {@code key}'s 1-based line in the new file; 0 for an old-side key or one that is not a line key. */
    private static int newLine(String key) {
        try {
            ReviewDiffRequests.ScrollTarget target = ReviewDiffRequests.scrollTarget(key);
            return target.side() == Side.RIGHT ? target.line() + 1 : 0;
        } catch (IllegalArgumentException e) {
            return 0;
        }
    }

    /** Back or Next on the bar. */
    private final class Step extends DumbAwareAction {
        private final boolean forward;

        Step(boolean forward) {
            super(forward ? "Next Hunk" : "Previous Hunk", null,
                    forward ? AllIcons.Actions.NextOccurence : AllIcons.Actions.PreviousOccurence);
            this.forward = forward;
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            if (forward) {
                flow.next();
            } else {
                flow.back();
            }
        }

        @Override
        public void update(@NotNull AnActionEvent e) {
            String key = flow.current().map(FlowModel.Hunk::key).orElse(null);
            e.getPresentation().setEnabled(key != null && !flow.finishing()
                    && (forward || flow.queue().indexOf(key) > 0));
        }

        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
        }
    }

    private final class OpenInEditor extends DumbAwareAction {
        OpenInEditor() {
            super(OPEN_IN_EDITOR, "Open this hunk in the project's editor", AllIcons.Actions.EditSource);
            ReviewWorkbenchEditor.showTextInToolbar(this);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            openInEditor();
        }

        @Override
        public void update(@NotNull AnActionEvent e) {
            ReviewDiffRequests.RequestContext context = loaded;
            e.getPresentation().setEnabled(context != null && context.worktreeFile().isPresent());
        }

        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
        }
    }

    @Override
    public void dispose() {
        endPanel();
        disposeWholeChange();
        shownHunk = null;
        failedIn = null;
    }

    /**
     * Makes the unified viewer {@code place}'s first choice, once per place:
     * side by side, each half of the centre is too narrow for a finding
     * card, which the platform clamps to the editor's viewport. Once only,
     * so the viewer's own Side-by-side toggle, which stores the same order,
     * keeps the reviewer's choice afterwards. EDT.
     */
    static void preferUnifiedOnce(String place) {
        PropertiesComponent properties = PropertiesComponent.getInstance();
        String applied = "drydock.review.unifiedDefault." + place;
        if (properties.getBoolean(applied)) {
            return;
        }
        DiffSettingsHolder.DiffSettings settings = DiffSettingsHolder.DiffSettings.getSettings(place);
        settings.setDiffToolsOrder(unifiedFirst(settings.getDiffToolsOrder()));
        properties.setValue(applied, true);
    }

    /** {@code order} with the unified viewer first and nothing else moved (pure). */
    static List<String> unifiedFirst(List<String> order) {
        String unified = UnifiedDiffTool.class.getCanonicalName();
        List<String> result = new ArrayList<>();
        result.add(unified);
        order.stream().filter(tool -> !tool.equals(unified)).forEach(result::add);
        return List.copyOf(result);
    }

    /** The platform's EDT hop: a diff panel builds editors, which needs the platform's write-intent lock. */
    private static void onEdt(Runnable action) {
        ApplicationManager.getApplication().invokeLater(action);
    }

    private static void requireEdt() {
        if (!EventQueue.isDispatchThread()) {
            throw new IllegalStateException("ReviewWorkbenchFlowView renders on the EDT");
        }
    }

    /** The hunk's diff: a processor on the flow place with a fixed request, so its viewer can be decorated. */
    private static final class FlowProcessor extends DiffRequestProcessor {
        private final DiffRequest request;

        FlowProcessor(Project project, DiffRequest request) {
            super(project, FLOW_PLACE);
            this.request = Objects.requireNonNull(request, "request");
        }

        @Override
        public void updateRequest(boolean scrollToChange, DiffUserDataKeysEx.ScrollToPolicy policy) {
            applyRequest(request, scrollToChange, policy);
        }
    }

    /** A vertical stack that takes the viewport's width, so its prose wraps instead of running past the edge. */
    private static final class WidthTrackingPanel extends JPanel implements Scrollable {
        WidthTrackingPanel() {
            super(new VerticalLayout(JBUI.scale(ReviewTypography.XL)));
        }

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
}
