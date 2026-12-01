package app.drydock.intellij.review.workbench.model;

import app.drydock.intellij.review.ReviewTabModel;
import app.drydock.review.ReviewAnnotation;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What the review workbench shows (spec §3): one immutable snapshot the
 * panes render, rebuilt off the EDT whenever the review's snapshot or one of
 * the workbench's own choices changes, then pushed to the panes on the EDT.
 *
 * @param subject  the review's subject in the header and tab title ("PR #930", a folder name)
 * @param mode     what is being reviewed; the header's mode chip
 * @param review   the whole review's snapshot (its header counts)
 * @param files    the navigator's files: {@code review} under {@code filter}
 * @param filter   the navigator's file filter
 * @param selected the path the diff shows, if any
 * @param view     how much of the file the diff shows
 * @param inbox    the findings inbox over the scope's full finding list (dismissed and resolved
 *                 included, which the file rows leave out)
 * @param navigator which navigator tab shows
 * @param sections the Sections tab and the section view
 * @param section  the selected section's key, when it is one of {@code sections}
 * @param outbox   the outbox's session lane
 * @param prDescription the pull request's description, in a pull request review that has one
 * @param baseNotice a caveat about the review's base branch for the header's meta line, when the
 *                   base could not be made fresh (a fetch failure); empty when the base is sound
 * @param flow     the flow review's queue over {@code review}, {@code navigator} and {@code sections},
 *                 built with the state
 */
public record WorkbenchState(String subject, Mode mode, ReviewTabModel.Snapshot review,
                             ReviewTabModel.Snapshot files, Filter filter, Optional<String> selected,
                             View view, InboxModel.Snapshot inbox, Navigator navigator,
                             SectionsModel.Snapshot sections, Optional<String> section,
                             OutboxModel.Snapshot outbox, Optional<String> prDescription,
                             Optional<String> baseNotice, FlowModel.Queue flow) {

    /** What is being reviewed: a scope that carries a pull request is reviewed as the pull request. */
    public enum Mode {
        LOCAL("Local changes"),
        PR("Pull request");

        private final String label;

        Mode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** The navigator's file filter. */
    public enum Filter { ALL, WITH_FINDINGS }

    /** How much of a file the diff shows: the changed regions only, or the whole file. */
    public enum View { CHANGES_ONLY, FULL_FILE }

    /** The navigator's tabs. */
    public enum Navigator { SECTIONS, FILES }

    public WorkbenchState {
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(review, "review");
        Objects.requireNonNull(files, "files");
        Objects.requireNonNull(filter, "filter");
        Objects.requireNonNull(selected, "selected");
        Objects.requireNonNull(view, "view");
        Objects.requireNonNull(inbox, "inbox");
        Objects.requireNonNull(navigator, "navigator");
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(outbox, "outbox");
        Objects.requireNonNull(prDescription, "prDescription");
        Objects.requireNonNull(baseNotice, "baseNotice");
        Objects.requireNonNull(flow, "flow");
    }

    /** This state with the pull request's description. */
    public WorkbenchState withPrDescription(Optional<String> description) {
        return new WorkbenchState(subject, mode, review, files, filter, selected, view, inbox, navigator, sections,
                section, outbox, description, baseNotice, flow);
    }

    /** This state with {@code notice} as the header's base caveat (empty clears it). */
    public WorkbenchState withBaseNotice(Optional<String> notice) {
        return new WorkbenchState(subject, mode, review, files, filter, selected, view, inbox, navigator, sections,
                section, outbox, prDescription, notice, flow);
    }

    /** This state with {@code next} as the outbox's session lane. */
    public WorkbenchState withOutbox(OutboxModel.Snapshot next) {
        return new WorkbenchState(subject, mode, review, files, filter, selected, view, inbox, navigator, sections,
                section, next, prDescription, baseNotice, flow);
    }

    private WorkbenchState withFlow(FlowModel.Queue queue) {
        return new WorkbenchState(subject, mode, review, files, filter, selected, view, inbox, navigator, sections,
                section, outbox, prDescription, baseNotice, queue);
    }

    /** The inbox choices a state is built with: which tab, under which scope. */
    public record InboxChoice(InboxModel.Tab tab, InboxModel.Scope scope) {
        public static final InboxChoice DEFAULT = new InboxChoice(InboxModel.Tab.TO_TRIAGE, InboxModel.Scope.ALL);

        public InboxChoice {
            Objects.requireNonNull(tab, "tab");
            Objects.requireNonNull(scope, "scope");
        }
    }

    /**
     * The navigator choices a state is built with: the tab the user picked, if
     * any, and the selected section's key, if any.
     */
    public record SectionsChoice(Optional<Navigator> navigator, Optional<String> section) {
        public static final SectionsChoice DEFAULT = new SectionsChoice(Optional.empty(), Optional.empty());

        public SectionsChoice {
            Objects.requireNonNull(navigator, "navigator");
            Objects.requireNonNull(section, "section");
        }
    }

    /** As the full {@link #of}, with no sections and the default navigator choice. */
    public static WorkbenchState of(String subject, Mode mode, ReviewTabModel.Snapshot review, Filter filter,
                                    Optional<String> selected, View view, List<ReviewAnnotation> findings,
                                    InboxChoice inbox) {
        return of(subject, mode, review, filter, selected, view, findings, inbox, SectionsModel.Snapshot.EMPTY,
                SectionsChoice.DEFAULT);
    }

    /** As the full {@link #of}, with no approved digests. */
    public static WorkbenchState of(String subject, Mode mode, ReviewTabModel.Snapshot review, Filter filter,
                                    Optional<String> selected, View view, List<ReviewAnnotation> findings,
                                    InboxChoice inbox, SectionsModel.Snapshot sections, SectionsChoice choice) {
        return of(subject, mode, review, filter, selected, view, findings, inbox, sections, choice, Set.of());
    }

    /**
     * Builds the state: the navigator's files are the review's under
     * {@code filter}, keeping the selected file; the inbox lists
     * {@code findings} under {@code inbox}'s tab and scope, the file scope
     * following the selected file. The navigator shows the user's tab, else
     * Sections when the agent's tour gives them, else Files; a selected
     * section that {@code sections} no longer has is dropped. The flow's
     * queue is built here ({@link FlowModel#of}), {@code approved} being the
     * digests an approved, current verdict covers. The outbox starts empty;
     * {@link #withOutbox} sets it.
     */
    public static WorkbenchState of(String subject, Mode mode, ReviewTabModel.Snapshot review, Filter filter,
                                    Optional<String> selected, View view, List<ReviewAnnotation> findings,
                                    InboxChoice inbox, SectionsModel.Snapshot sections, SectionsChoice choice,
                                    Set<String> approved) {
        Objects.requireNonNull(review, "review");
        Objects.requireNonNull(filter, "filter");
        Objects.requireNonNull(inbox, "inbox");
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(choice, "choice");
        ReviewTabModel.Snapshot files = filter == Filter.WITH_FINDINGS ? review.withFindingsOnly(selected) : review;
        Navigator navigator = choice.navigator().orElse(
                sections.source() == SectionsModel.Source.TOUR ? Navigator.SECTIONS : Navigator.FILES);
        Optional<String> section = choice.section().filter(key -> sections.section(key).isPresent());
        WorkbenchState state = new WorkbenchState(subject, mode, review, files, filter, selected, view,
                InboxModel.snapshot(findings, inbox.tab(), inbox.scope(), selected), navigator, sections, section,
                OutboxModel.Snapshot.EMPTY, Optional.empty(), Optional.empty(), FlowModel.Queue.EMPTY);
        return state.withFlow(FlowModel.of(state, approved));
    }

    /** The selected section, when the Sections tab shows and one is selected. */
    public Optional<SectionsModel.Section> shownSection() {
        return navigator == Navigator.SECTIONS ? section.flatMap(sections::section) : Optional.empty();
    }

    /** The header's progress text: the whole review's {@code k / n reviewed}. */
    public String progressText() {
        return review.headerText();
    }
}
