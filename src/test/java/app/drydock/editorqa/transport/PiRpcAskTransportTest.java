package app.drydock.editorqa.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import app.drydock.domain.AgentBinding;
import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedAgentSession.SessionPurpose;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.PrLink;
import app.drydock.domain.PrState;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;
import app.drydock.editorqa.EditorAskLane.EventKind;
import app.drydock.editorqa.EditorAskLane.WriteOutcome;
import app.drydock.editorqa.EditorAskPorts.LaunchOutcome;
import app.drydock.editorqa.EditorAskPorts.LaunchRequest;
import app.drydock.editorqa.EditorAskPorts.LaunchResult;
import app.drydock.editorqa.EditorAskPorts.Resumability;
import app.drydock.editorqa.EditorAskPrompt;
import app.drydock.editorqa.transport.PiRpcAskTransport.Host;
import app.drydock.testing.Hosts;

/**
 * The transport against a scripted fake {@code pi --mode rpc}: a bash child
 * speaking the same LF-delimited JSONL records on pipes. Pins the wire
 * contract the transport depends on: prompt acceptance as SUBMITTED evidence,
 * {@code agent_settled} as the settle path (commit strictly before END/READY),
 * streamed text as the answer, dialog cancellation, child death as ERROR plus
 * execution end, and refusal without spurious turn evidence.
 */
final class PiRpcAskTransportTest {

    private static final long WAIT_SECONDS = 10;

    @TempDir
    Path temp;

    /** What the transport reported, in report order. */
    private record Reported(String kind, String executionId, long generation,
                            EventKind event, String marker, long cursor, String conversationId, String answer) {
    }

    private static final class RecordingHost implements Host {
        private final ConcurrentLinkedQueue<Reported> reports = new ConcurrentLinkedQueue<>();
        private volatile Thread commitThread;

        List<Reported> all() {
            return List.copyOf(reports);
        }

        boolean seen(String kind) {
            return reports.stream().anyMatch(r -> r.kind().equals(kind));
        }

        boolean seenEvent(EventKind kind) {
            return reports.stream().anyMatch(r -> "event".equals(r.kind()) && r.event == kind);
        }

        long count(String kind) {
            return reports.stream().filter(r -> r.kind().equals(kind)).count();
        }

        @Override
        public void conversationProven(String root, String executionId, long generation, String conversationId) {
            reports.add(new Reported("proven", executionId, generation, null, null, 0, conversationId, null));
        }

        @Override
        public void event(String root, String executionId, long generation, EventKind kind, String marker,
                          long cursor) {
            reports.add(new Reported("event", executionId, generation, kind, marker, cursor, null, null));
        }

        @Override
        public void failure(String root, String executionId, long generation, String marker, long cursor,
                            String reason) {
            reports.add(new Reported("failure", executionId, generation, null, marker, cursor, null, reason));
            Host.super.failure(root, executionId, generation, marker, cursor, reason);
        }

        @Override
        public void answerDelta(String root, String executionId, String marker, String delta) {
            reports.add(new Reported("delta", executionId, 0, null, marker, 0, null, delta));
        }

        @Override
        public boolean commit(String root, UUID rowId, long generation, String marker, String answer) {
            commitThread = Thread.currentThread();
            reports.add(new Reported("commit", null, generation, null, marker, 0, null, answer));
            return true;
        }

        @Override
        public void executionEnded(String root, String executionId, long generation) {
            reports.add(new Reported("ended", executionId, generation, null, null, 0, null, null));
        }
    }

    // ---- scenarios ----

    @Test
    void launchStreamsAnswerAndSettlesWithCommit() throws Exception {
        Path fake = fakePi("""
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"prompt"'*)
                      rid=$(printf '%s' "$line" | sed -n 's/.*"id":\\([0-9][0-9]*\\).*/\\1/p')
                      printf '%s\\n' "{\\\"type\\\":\\\"response\\\",\\\"command\\\":\\\"prompt\\\",\\\"id\\\":$rid,\\\"success\\\":true,\\\"data\\\":{\\\"disposition\\\":\\\"started\\\"}}"
                      printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"AN"}}'
                      printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":0,"content":"ANSWER TEXT"}}'
                      printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"message_end"}}'
                      printf '%s\\n' '{"type":"agent_end","messages":[],"willRetry":false}'
                      printf '%s\\n' '{"type":"agent_settled","aborted":false}'
                      ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest request = request("qa-1");
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            LaunchResult result = transport.launch(request);
            assertEquals(LaunchOutcome.STARTED, result.outcome(), () -> "launch: " + result.reason()
                    + " | trace=" + safeRead(temp.resolve("fake-trace.txt")));
            assertTrue(result.credentialGeneration() >= 0, "the launch carries the transport generation");
            awaitTrue(() -> host.seen("proven") && host.seenEvent(EventKind.READY),
                    "turn evidence and settle did not arrive; trace=" + safeRead(temp.resolve("fake-trace.txt")));
            List<Reported> all = host.all();
            assertTrue(all.stream().anyMatch(r -> "proven".equals(r.kind())
                    && request.executionId().equals(r.executionId())), "conversation proven for the launch");
            assertTrue(host.seenEvent(EventKind.SUBMITTED), "submitted evidence");
            assertTrue(all.stream().anyMatch(r -> "delta".equals(r.kind()) && "AN".equals(r.answer())),
                    "streamed delta");
            assertTrue(all.stream().anyMatch(r -> "commit".equals(r.kind()) && "ANSWER TEXT".equals(r.answer())
                    && "qa-qa-1".equals(r.marker())), "answer committed under the turn marker");
            assertTrue(host.seenEvent(EventKind.END) && host.seenEvent(EventKind.READY), "terminal events");
            assertTrue(all.stream().noneMatch(r -> "ended".equals(r.kind())), "child still alive after settling");
            // commit strictly before the terminal events: the lane settles ANSWERED, never NO_ANSWER
            int commitAt = all.indexOf(all.stream().filter(r -> "commit".equals(r.kind())).findFirst().orElseThrow());
            int endAt = all.indexOf(all.stream().filter(r -> r.event == EventKind.END).findFirst().orElseThrow());
            assertTrue(commitAt < endAt, "commit precedes END");
            // cursors strictly increase
            List<Long> cursors = all.stream().filter(r -> "event".equals(r.kind()))
                    .map(Reported::cursor).toList();
            for (int i = 1; i < cursors.size(); i++) {
                assertTrue(cursors.get(i) > cursors.get(i - 1), "cursors strictly increase: " + cursors);
            }
        }
    }

    @Test
    void followUpWriteDeliversSecondTurn() throws Exception {
        Path fake = fakePi("""
                turns=0
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"prompt"'*)
                      turns=$((turns+1))
                      rid=$(printf '%s' "$line" | sed -n 's/.*"id":\\([0-9][0-9]*\\).*/\\1/p')
                      printf '%s\\n' "{\\\"type\\\":\\\"response\\\",\\\"command\\\":\\\"prompt\\\",\\\"id\\\":$rid,\\\"success\\\":true,\\\"data\\\":{\\\"disposition\\\":\\\"started\\\"}}"
                      printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":0,"content":"TURN'$turns'"}}'
                      printf '%s\\n' '{"type":"agent_settled","aborted":false}'
                      ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest first = request("qa-1");
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            LaunchResult firstLaunch = transport.launch(first);
            assertEquals(LaunchOutcome.STARTED, firstLaunch.outcome(), () -> "launch: " + firstLaunch.reason());
            awaitTrue(() -> host.seenEvent(EventKind.READY), "first turn did not settle");
            WriteOutcome outcome = transport.write("qa-1", first.generation(), promptFor("qa-2"));
            assertEquals(WriteOutcome.DELIVERED, outcome);
            awaitTrue(() -> host.all().stream().anyMatch(r -> "commit".equals(r.kind()) && "TURN2".equals(r.answer())),
                    "second turn's answer was not committed");
            assertTrue(host.seenEvent(EventKind.SUBMITTED), "second turn submitted");
        }
    }

    @Test
    void dialogsAreCancelledUsingTheOriginalId() throws Exception {
        Path fake = fakePi("""
                IFS= read -r line
                prompt_reply started
                printf '%s\\n' '{"type":"extension_ui_request","method":"editor"}'
                printf '%s\\n' '{"type":"extension_ui_request","id":17,"method":"select"}'
                IFS= read -r reply
                printf '%s\\n' "$reply" > dialog-receipt
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","content":"OK"}}'
                printf '%s\\n' '{"type":"agent_settled","aborted":false}'
                while IFS= read -r line; do :; done
                """);
        RecordingHost host = new RecordingHost();
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(request("qa-1")).outcome());
            awaitTrue(() -> host.seen("commit"), "turn did not settle despite dialogs");
            String reply = Files.readString(temp.resolve("dialog-receipt"));
            assertTrue(reply.contains("\"id\":17"), reply);
            assertTrue(reply.contains("\"cancelled\":true"), reply);
            assertFalse(host.seen("ended"), "child still alive");
        }
    }

    @Test
    void stopAbortsTheTurnAndEndsTheExecution() throws Exception {
        Path fake = fakePi("""
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"prompt"'*) prompt_reply started ;;
                    *'"type":"abort"'*) abort_reply ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest request = request("qa-1");
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(request).outcome());
            assertTrue(host.seenEvent(EventKind.SUBMITTED));
            transport.stop("qa-1");
            awaitTrue(() -> host.seen("ended"), "execution did not end on stop");
            assertEquals("abort\n", Files.readString(temp.resolve("abort-receipt")));
            assertEquals(1, host.count("ended"));
            assertFalse(host.seen("commit"));
            assertFalse(host.seenEvent(EventKind.ERROR), "intentional stop is not a channel failure");
            assertTrue(host.all().stream().anyMatch(r -> "ended".equals(r.kind())
                    && request.executionId().equals(r.executionId()) && request.generation() == r.generation()));
        }
    }

    @Test
    void childDeathMidTurnFailsTheTurnAndEndsTheExecution() throws Exception {
        Path fake = fakePi("""
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"prompt"'*)
                      rid=$(printf '%s' "$line" | sed -n 's/.*"id":\\([0-9][0-9]*\\).*/\\1/p')
                      printf '%s\\n' "{\\\"type\\\":\\\"response\\\",\\\"command\\\":\\\"prompt\\\",\\\"id\\\":$rid,\\\"success\\\":true,\\\"data\\\":{\\\"disposition\\\":\\\"started\\\"}}"
                      exit 3
                      ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest request = request("qa-1");
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(request).outcome());
            awaitTrue(() -> host.seenEvent(EventKind.ERROR) && host.seen("ended"),
                    "child death did not fail the turn");
            assertTrue(host.all().stream().noneMatch(r -> "commit".equals(r.kind())), "nothing committed");
            assertFalse(host.seenEvent(EventKind.READY), "no readiness after a dead child");
        }
    }

    @Test
    void refusedPromptReportsRefusalWithoutTurnEvidence() throws Exception {
        Path fake = fakePi("""
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"prompt"'*)
                      rid=$(printf '%s' "$line" | sed -n 's/.*"id":\\([0-9][0-9]*\\).*/\\1/p')
                      printf '%s\\n' "{\\\"type\\\":\\\"response\\\",\\\"command\\\":\\\"prompt\\\",\\\"id\\\":$rid,\\\"success\\\":false,\\\"error\\\":\\\"nope\\\"}\"
                      ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            LaunchResult result = transport.launch(request("qa-1"));
            assertEquals(LaunchOutcome.REFUSED, result.outcome(), () -> "launch: " + result.reason());
            assertTrue(result.reason() != null && !result.reason().isBlank(), "refusal carries a reason");
            Thread.sleep(200);
            assertTrue(host.all().stream().noneMatch(r -> "event".equals(r.kind())),
                    "no turn evidence for a refused launch");
            assertTrue(host.all().stream().noneMatch(r -> "ended".equals(r.kind())),
                    "no execution end for a never-started execution");
        }
    }

    @Test
    void resumeVerificationReadsThePiSessionStore() throws Exception {
        Path fake = fakePi("while IFS= read -r line; do :; done\n");
        RecordingHost host = new RecordingHost();
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            // The fake child writes no session file, so nothing exists under the checkout's bucket.
            assertEquals(Resumability.LOST, transport.verifyConversation(temp.toString(), "no-such-session"));
        }
    }

    @Test
    void completedBlocksAccumulateInWireOrderAndDeltasStayPreviewOnly() throws Exception {
        Path fake = fakePi("""
                IFS= read -r line
                prompt_reply started
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"fi"}}'
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":0,"content":"first"}}'
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":2,"content":"second"}}'
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":2,"content":"second"}}'
                printf '%s\\n' '{"type":"message_end"}'
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":0,"content":"third"}}'
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"unfinished"}}'
                printf '%s\\n' '{"type":"agent_settled","aborted":false}'
                while IFS= read -r line; do :; done
                """);
        RecordingHost host = new RecordingHost();
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(request("qa-1")).outcome());
            awaitTrue(() -> host.seenEvent(EventKind.READY), "turn did not settle");
            assertEquals(List.of("first\n\nsecond\n\nthird"), host.all().stream()
                    .filter(r -> "commit".equals(r.kind())).map(Reported::answer).toList());
            assertEquals(List.of("fi", "unfinished"), host.all().stream()
                    .filter(r -> "delta".equals(r.kind())).map(Reported::answer).toList());
        }
    }

    @Test
    void malformedMismatchedAndDuplicateResponsesNeverSubmitATurn() throws Exception {
        Path fake = fakePi("""
                IFS= read -r line
                rid=$(request_id)
                for bad_id in 1.5 9223372036854775808 999; do
                  printf '{"type":"response","command":"prompt","id":%s,"success":true,"data":{"disposition":"started"}}\\n' "$bad_id"
                done
                printf '%s\\n' '{"type":"response","command":"prompt","success":true,"data":{"disposition":"started"}}'
                printf '{"type":"response","command":"abort","id":%s,"success":true}\\n' "$rid"
                prompt_reply started
                prompt_reply started
                printf '%s\\n' '{"type":"agent_settled","aborted":true}'
                IFS= read -r line
                printf '{"type":"response","command":"prompt","id":%s,"success":true,"data":{"disposition":"started"}}\\n' "$rid"
                prompt_reply handled
                while IFS= read -r line; do :; done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest req = request("qa-1");
        try (PiRpcAskTransport transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(req).outcome());
            awaitTrue(() -> host.seenEvent(EventKind.READY), "malformed replies killed the reader");
            assertEquals(WriteOutcome.REFUSED, transport.write(req.executionId(), req.generation(), promptFor("next")));
            assertEquals(List.of("qa-qa-1"), host.all().stream().filter(r -> r.event() == EventKind.SUBMITTED)
                    .map(Reported::marker).toList());
            assertTrue(transport.owns(req.executionId()), "a definitive handled reply permits reuse");
        }
    }

    @Test
    void initialTimeoutEndsTheExecutionButDoesNotRefuseAnAmbiguousPrompt() throws Exception {
        Path fake = fakePi("""
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"abort"'*) abort_reply ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest req = request("qa-1");
        try (var transport = new PiRpcAskTransport(host, r -> fake, Runnable::run, Duration.ofMillis(500))) {
            assertEquals(LaunchOutcome.FAILED, transport.launch(req).outcome());
            awaitTrue(() -> host.seen("ended"), "timed-out launch did not end");
            assertFalse(transport.owns(req.executionId()));
            assertFalse(host.seenEvent(EventKind.SUBMITTED));
        }
    }

    @Test
    void queuedAndUnknownPromptRepliesRetireInsteadOfSubmitting() throws Exception {
        for (String disposition : List.of("queued", "unknown")) {
            Path fake = fakePi("""
                    while IFS= read -r line; do
                      case "$line" in
                        *'"type":"prompt"'*) prompt_reply '%s' ;;
                        *'"type":"abort"'*) abort_reply ;;
                      esac
                    done
                    """.formatted(disposition));
            RecordingHost host = new RecordingHost();
            try (var transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
                assertEquals(LaunchOutcome.FAILED, transport.launch(request("qa-1")).outcome());
                awaitTrue(() -> host.seen("ended"), "unexpected disposition did not end the execution");
                assertFalse(host.seenEvent(EventKind.SUBMITTED));
                assertFalse(host.seen("proven"));
            }
        }
    }

    @Test
    void followUpTimeoutAbortsAndRetiresTheChildWithoutReusingIt() throws Exception {
        Path fake = fakePi("""
                IFS= read -r line
                prompt_reply started
                printf '%s\\n' '{"type":"agent_settled","aborted":true}'
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"abort"'*) abort_reply ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest req = request("qa-1");
        try (var transport = new PiRpcAskTransport(host, r -> fake, Runnable::run, Duration.ofSeconds(1))) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(req).outcome());
            awaitTrue(() -> host.seenEvent(EventKind.READY), "first turn did not settle");
            assertEquals(WriteOutcome.FAILED, transport.write(req.executionId(), req.generation(), promptFor("next")));
            awaitTrue(() -> host.seen("ended"), "ambiguous write did not end the execution");
            assertTrue(Files.exists(temp.resolve("abort-receipt")));
            assertFalse(transport.owns(req.executionId()));
            assertEquals(WriteOutcome.REFUSED, transport.write(req.executionId(), req.generation(), promptFor("third")));
        }
    }

    @Test
    void stdoutLossClosesAChildStillWaitingForStdin() throws Exception {
        assertChannelFailure("exec 1>&-", "output stream closed");
    }

    @Test
    void oversizedUnterminatedRecordClosesTheChannel() throws Exception {
        assertChannelFailure("/usr/bin/head -c " + (PiRpcClient.MAX_RECORD_BYTES + 1) + " /dev/zero", "record exceeded");
    }

    private void assertChannelFailure(String damage, String reason) throws Exception {
        Path fake = fakePi("IFS= read -r line\nprompt_reply started\n" + damage + "\n"
                + "while IFS= read -r line; do :; done\nprintf 'exited' > process-exit\n");
        RecordingHost host = new RecordingHost();
        LaunchRequest req = request("qa-1");
        try (var transport = new PiRpcAskTransport(host, r -> fake, null)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(req).outcome());
            awaitTrue(() -> host.seen("ended"), "reader loss left the execution running");
            assertTrue(Files.exists(temp.resolve("process-exit")), "execution end requires the child to exit");
            assertFalse(transport.owns(req.executionId()));
            assertTrue(host.all().stream().anyMatch(r -> "failure".equals(r.kind()) && r.answer().contains(reason)));
            assertFalse(host.seen("commit"));
        }
    }

    @Test
    void invalidAndOversizedAnswersNeverReachCommit() throws Exception {
        for (String secondBlock : List.of("\\u001b", "b".repeat(4_001))) {
            Path fake = fakePi("""
                    IFS= read -r line
                    prompt_reply started
                    printf '%%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":0,"content":"%s"}}'
                    printf '%%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":1,"content":"%s"}}'
                    printf '%%s\\n' '{"type":"agent_settled","aborted":false}'
                    while IFS= read -r line; do :; done
                    """.formatted("a".repeat(4_000), secondBlock));
            RecordingHost host = new RecordingHost();
            try (var transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
                assertEquals(LaunchOutcome.STARTED, transport.launch(request("qa-1")).outcome());
                awaitTrue(() -> host.seenEvent(EventKind.ERROR), "invalid generated output did not fail the turn");
                assertFalse(host.seen("commit"));
            }
        }
    }

    @Test
    void replacingARowReportsTheExactPreviousExecutionEndedAndUsesAFreshEnvironment() throws Exception {
        Path fake = fakePi("""
                printf '%s\\n' "$PI_SESSION_ID" >> provider-session-ids
                while IFS= read -r line; do
                  case "$line" in
                    *'"type":"prompt"'*)
                      prompt_reply started
                      printf '%s\\n' '{"type":"agent_settled","aborted":true}' ;;
                    *'"type":"abort"'*) abort_reply ;;
                  esac
                done
                """);
        RecordingHost host = new RecordingHost();
        LaunchRequest first = request("qa-1");
        LaunchRequest second = new LaunchRequest(first.row(), first.root(), "qa-2", first.generation() + 1,
                AgentKind.PI, Optional.empty(), Optional.empty(), promptFor("qa-2"));
        try (var transport = new PiRpcAskTransport(host, r -> fake, Runnable::run)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(first).outcome());
            awaitTrue(() -> host.seenEvent(EventKind.READY), "first turn did not settle");
            assertEquals(LaunchOutcome.STARTED, transport.launch(second).outcome());
            assertTrue(host.all().stream().anyMatch(r -> "ended".equals(r.kind())
                    && first.executionId().equals(r.executionId()) && first.generation() == r.generation()));
            List<String> ids = Files.readAllLines(temp.resolve("provider-session-ids"));
            assertEquals(2, ids.size());
            assertEquals(2L, ids.stream().map(UUID::fromString).distinct().count());
        }
    }

    @Test
    void closingStopsTheOwnedSettleThreadButLeavesAnInjectedExecutorOpen() throws Exception {
        Path fake = fakePi("""
                IFS= read -r line
                prompt_reply started
                printf '%s\\n' '{"type":"message_update","assistantMessageEvent":{"type":"text_end","content":"OK"}}'
                printf '%s\\n' '{"type":"agent_settled","aborted":false}'
                while IFS= read -r line; do :; done
                """);
        RecordingHost host = new RecordingHost();
        try (var transport = new PiRpcAskTransport(host, r -> fake, null)) {
            assertEquals(LaunchOutcome.STARTED, transport.launch(request("owned")).outcome());
            awaitTrue(() -> host.seen("commit"), "owned settle executor did not commit");
        }
        awaitTrue(() -> !host.commitThread.isAlive(), "owned settle thread survived close");
        try (var injected = Executors.newSingleThreadExecutor()) {
            RecordingHost second = new RecordingHost();
            try (var transport = new PiRpcAskTransport(second, r -> fake, injected)) {
                assertEquals(LaunchOutcome.STARTED, transport.launch(request("injected")).outcome());
                awaitTrue(() -> second.seen("commit"), "injected settle executor did not commit");
            }
            assertFalse(injected.isShutdown());
        }
    }

    // ---- harness ----

    private LaunchRequest request(String executionId) {
        return new LaunchRequest(row().id(), temp.toString(), executionId, 42L, AgentKind.PI,
                Optional.empty(), Optional.empty(), promptFor("qa-" + executionId));
    }

    private ManagedAgentSession row() {
        return new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.newId(), "Drydock Q&A — repo",
                new AgentBinding(AgentKind.PI, Optional.empty(), Optional.empty(), SessionMode.READ_ONLY),
                new SessionWorkspace(temp, Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty())
                .toBuilder().purpose(SessionPurpose.EDITOR_QA).build();
    }

    /** A tab-shaped prompt exactly as the coordinator sends it: instruction, then the envelope. */
    private static String promptFor(String questionId) {
        return "Answer the question. " + EditorAskPrompt.ENVELOPE_MARKER
                + "{\"questionId\":\"" + questionId + "\",\"question\":\"What?\"}";
    }

    private Path fakePi(String body) throws IOException {
        Hosts.assumePosixShell();
        Path script = temp.resolve("fake-pi-" + UUID.randomUUID() + ".sh");
        // /bin/bash, never /usr/bin/env: the Gradle test worker may run without a usable PATH.
        Files.writeString(script, """
                #!/bin/bash
                request_id() {
                  printf '%s' "$line" | sed -n 's/.*"id":\\([0-9][0-9]*\\).*/\\1/p'
                }
                prompt_reply() {
                  printf '{"type":"response","command":"prompt","id":%s,"success":true,"data":{"disposition":"%s"}}\\n' "$(request_id)" "$1"
                }
                abort_reply() {
                  printf 'abort\\n' > abort-receipt
                  printf '{"type":"response","command":"abort","id":%s,"success":true}\\n' "$(request_id)"
                  printf '%s\\n' '{"type":"agent_settled","aborted":true}'
                }
                """ + body);
        assertTrue(script.toFile().setExecutable(true), "fake pi script must be executable");
        return script;
    }

    private static String safeRead(Path file) {
        try {
            return Files.readString(file);
        } catch (Exception e) {
            return "<unreadable: " + e + ">";
        }
    }

    private static void awaitTrue(BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(condition.getAsBoolean(), message);
    }
}
