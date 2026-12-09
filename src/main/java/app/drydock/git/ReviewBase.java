package app.drydock.git;

import java.util.Objects;

/**
 * The revision a review diffs against, and how that was decided.
 *
 * <p>The provenance is not decoration. A base of {@code master} in a
 * repository where every branch is cut from {@code develop} turns a
 * five-file review into fourteen hundred files, and the only symptom the
 * reader gets is a diff that looks like someone else's work. A stale
 * remote-tracking ref does the same by another route: every commit merged
 * upstream since the last fetch sits between the stale merge-base and HEAD,
 * and the review renders it as the branch's work. Carrying how the base was
 * chosen -- and whether it could be made fresh -- lets the review header say
 * so instead of leaving the reader to guess why the diff looks like someone
 * else's work.</p>
 */
public record ReviewBase(String ref, Origin origin) {

    /** How {@link #ref} was arrived at, in descending order of authority. */
    public enum Origin {
        /** The PR's declared branch or an exact commit with no known refresh issue. */
        PULL_REQUEST("declared by the pull request"),
        /** The exact base commit measured for a PR explicitly selected by URL. */
        PULL_REQUEST_PINNED("pinned to the selected pull request's base commit"),
        /** The declared branch could not be refreshed; use its last-known local or tracking ref. */
        PULL_REQUEST_STALE("declared by the pull request, but the base branch could not be fetched"),
        /** The refresh could not confirm the exact listed commit, which is available locally. */
        PULL_REQUEST_PIN_UNREFRESHED("pinned to the listed pull request commit without a refresh"),
        /** The declared branch resolves, but the listed commit is still missing locally. */
        PULL_REQUEST_UNCONFIRMED("declared by the pull request, but its listed commit is unavailable"),
        /** Neither the declared branch nor its listed commit resolves; use a heuristic base. */
        PULL_REQUEST_FALLBACK("pull request base unavailable — using a fallback"),
        /** The integration branch containing the most of this checkout's history. */
        FORKED_FROM("forked from"),
        /** Nothing could be measured; the repository default is a guess. */
        DEFAULT_UNMEASURED("repository default — could not measure");

        private final String description;

        Origin(String description) {
            this.description = description;
        }

        public String description() {
            return description;
        }
    }

    public ReviewBase {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(origin, "origin");
    }
}
