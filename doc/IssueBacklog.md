# Process an issue backlog

Right-click **GitHub Issues** or an individual **Jira group** under a local repository and choose **Process backlog…**. Drydock takes a fresh snapshot of that node's listing, independent of the tree's search filter. Only issues labeled `triaged` qualify. Drydock hands GitHub issues to the launcher newest-updated first, with the lower issue number first on a tie. Worktree creation and session startup can finish in a different order. Jira issues keep the group's JQL result order. The existing issue listings are bounded to 100 results per query; issues outside the snapshot or added later wait for another run.

Set **Parallel sessions** to a value from 1 to 16. The default is 4. Each issue starts in its own writable worktree with the repository's launch defaults and the same implementation workflow as **Implement…**. Drydock skips known implementation sessions and issues linked to open pull requests, including drafts. It checks the repository's bounded open-PR listing; a Jira backlog without a configured GitHub repository can proceed with a warning if that check is unavailable.

A session occupies its slot while it launches and until you confirm **Done with this session…**. A stopped, idle, or crashed agent does not free its slot. A failed launch is reported and skipped, without retrying in that run. Finishing a session does not close its issue.

Choose **Cancel backlog processing** on the same node to stop launching queued issues. Sessions already handed to the launcher are left alone; finishing them cannot restart the canceled queue. Deleting a Jira group or closing the IDE window that started the backlog also cancels its queue. Drydock does not save the queue or resume it on restart.
