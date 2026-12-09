package app.drydock.domain;

import java.net.URI;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A session's explicit target, independent of the PR published from its working branch. */
public record PullRequestTarget(String repository, int number) {

    private static final Pattern REPOSITORY = Pattern.compile(
            "[A-Za-z0-9.-]+/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    private static final Pattern PATH = Pattern.compile("/([^/]+)/([^/]+)/pull/([1-9][0-9]*)/?");
    private static final Pattern BROWSER_PATH = Pattern.compile("/([A-Za-z0-9_-]+)/([A-Za-z0-9_.-]+)/pull/([1-9][0-9]*)"
            + "(?:/(?:files|changes|commits|checks)(?:/[^/]+)*)?/?");

    public PullRequestTarget {
        Objects.requireNonNull(repository, "repository");
        if (!REPOSITORY.matcher(repository).matches() || number <= 0) {
            throw new IllegalArgumentException("A PR target needs HOST/OWNER/REPO and a positive number");
        }
    }

    public String url() {
        return "https://" + repository + "/pull/" + number;
    }

    /** A pasted GitHub PR link, including browser tabs and comment anchors. Persist only the PR identity. */
    public static PullRequestTarget fromReviewUrl(String input) {
        URI uri = URI.create(input.strip());
        Matcher match = BROWSER_PATH.matcher(uri.getRawPath() == null ? "" : uri.getRawPath());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"github.com".equalsIgnoreCase(uri.getHost())
                || uri.getUserInfo() != null || uri.getPort() != -1 || !match.matches()
                || match.group(1).startsWith("-") || match.group(2).startsWith("-")
                || match.group(2).equals(".") || match.group(2).equals("..")) {
            throw new IllegalArgumentException("Use an HTTPS GitHub.com pull request link.");
        }
        return new PullRequestTarget("github.com/" + match.group(1) + "/" + match.group(2),
                Integer.parseInt(match.group(3)));
    }

    public boolean samePullRequest(PullRequestTarget other) {
        return number == other.number && repository.equalsIgnoreCase(other.repository);
    }

    public static PullRequestTarget fromUrl(String url) {
        URI uri = URI.create(url);
        Matcher path = PATH.matcher(uri.getPath() == null ? "" : uri.getPath());
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getPort() != -1 || uri.getQuery() != null || uri.getFragment() != null || !path.matches()) {
            throw new IllegalArgumentException("Use an HTTPS pull request URL");
        }
        return new PullRequestTarget(uri.getHost() + "/" + path.group(1) + "/" + path.group(2),
                Integer.parseInt(path.group(3)));
    }
}
