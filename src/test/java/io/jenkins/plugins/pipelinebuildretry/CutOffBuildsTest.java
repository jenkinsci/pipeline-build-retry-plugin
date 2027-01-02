package io.jenkins.plugins.pipelinebuildretry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Action;
import hudson.model.Cause;
import hudson.model.CauseAction;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import hudson.model.queue.QueueListener;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.TimeUnit;
import jenkins.model.Jenkins;
import org.apache.commons.io.FileUtils;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowDurabilityHint;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.job.properties.DurabilityHintJobProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class CutOffBuildsTest {

    private static final String RUNNING = "echo 'here'\nsleep 300";

    private static File home;
    private static File crashed;
    private static String copyWhen;
    private static boolean turnOffWhenQueued;

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @AfterEach
    void forget() throws IOException {
        copyWhen = null;
        turnOffWhenQueued = false;
        if (crashed != null) {
            FileUtils.deleteDirectory(crashed);
        }
    }

    // A crash is a copy of the home taken while Jenkins runs, put back once it stopped.
    private static void copyHome() {
        try {
            crashed = new File(home.getParentFile(), home.getName() + "-crashed");
            FileUtils.copyDirectory(home, crashed);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Copies the home before the plugin's listener decides. */
    @TestExtension
    public static class Before extends RunListener<WorkflowRun> {
        @Override
        public void onCompleted(WorkflowRun run, TaskListener listener) {
            if ("before".equals(copyWhen)) {
                copyHome();
            }
        }
    }

    /** Copies the home as the retry enters the queue, before the queue is saved. */
    @TestExtension
    public static class Queuing extends QueueListener {
        @Override
        public void onEnterWaiting(Queue.WaitingItem item) {
            if ("queuing".equals(copyWhen)) {
                copyHome();
            }
            if (turnOffWhenQueued) {
                BuildRetryGlobalConfiguration.get().setEnabled(false);
            }
        }
    }

    private static WorkflowJob job(JenkinsRule j, BuildRetryJobProperty retry, String script) throws Exception {
        home = j.jenkins.getRootDir();
        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.addProperty(retry);
        // Saves no steps while it runs, so Jenkins cannot load them after a crash.
        p.addProperty(new DurabilityHintJobProperty(FlowDurabilityHint.PERFORMANCE_OPTIMIZED));
        p.setDefinition(new CpsFlowDefinition(script, true));
        return p;
    }

    private static BuildRetryJobProperty retry(int max) throws Exception {
        BuildRetryJobProperty retry = new BuildRetryJobProperty();
        retry.setMaxSchedule(max);
        return retry;
    }

    private void crashWhileRunning(BuildRetryJobProperty retry, String script, Action... actions) throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = job(j, retry, script);
            WorkflowRun run = p.scheduleBuild2(0, actions).waitForStart();
            j.waitForMessage("Sleeping for", run);
            copyHome();
        });
        putBack();
    }

    private void crashWhileEnding(String script, boolean durable) throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = job(j, retry(2), script);
            if (durable) {
                p.removeProperty(DurabilityHintJobProperty.class);
            }
            copyWhen = "before";
            j.waitForCompletion(p.scheduleBuild2(0).waitForStart());
        });
        copyWhen = null;
        putBack();
        // The listeners' order is not fixed, so drop a retry that was queued already: here the crash came first.
        Files.deleteIfExists(home.toPath().resolve("queue.xml"));
        String xml = Files.readString(home.toPath().resolve("jobs/p/builds/1/build.xml"));
        assertFalse(xml.contains("DecidedAction"), "the decision was not saved yet");
    }

    private static void putBack() throws IOException {
        FileUtils.deleteDirectory(home);
        FileUtils.moveDirectory(crashed, home);
    }

    private static WorkflowJob job(JenkinsRule j) {
        return j.jenkins.getItemByFullName("p", WorkflowJob.class);
    }

    private static List<Queue.Item> sweep(WorkflowJob p) {
        CutOffBuilds.sweep(System.currentTimeMillis());
        return Jenkins.get().getQueue().getItems(p);
    }

    @Test
    void aBuildCutOffWhileItRanIsRetriedOnce() throws Throwable {
        crashWhileRunning(retry(2), RUNNING);
        sessions.then(j -> {
            WorkflowJob p = job(j);
            List<Queue.Item> items = sweep(p);
            assertEquals(1, items.size(), "one retry queued");
            BuildRetryAction a = items.get(0).getAction(BuildRetryAction.class);
            assertEquals(1, a.getRetryCount(), "first retry");
            assertEquals(1, a.getParentBuildNumber(), "of the cut-off build");
            assertTrue(a.isAfterCutOff(), "remembered as the retry of a cut-off build");
            WorkflowRun run = p.getBuildByNumber(1);
            j.assertBuildStatus(Result.FAILURE, run);
            j.assertLogContains("[Build Retry] a controller restart cut this build off; deciding now", run);
            j.assertLogContains("[Build Retry] FAILURE → retry 1/2 in 300s", run);
            assertEquals("queued", run.getAction(DecidedAction.class).getOutcome(), "decided");
            assertEquals(1, sweep(p).size(), "a second sweep adds nothing");
        });
        sessions.then(j -> assertEquals(1, sweep(job(j)).size(), "the next restart adds nothing"));
    }

    @Test
    void aBuildWhoseDecisionTheCrashLostIsRetried() throws Throwable {
        crashWhileEnding("error 'boom'", true);
        sessions.then(j -> assertEquals(1, sweep(job(j)).size(), "one retry queued"));
    }

    @Test
    void aBuildThatPassedIsNotRetriedWhenJenkinsDiesAsItEnds() throws Throwable {
        crashWhileEnding("echo 'fine'", true);
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertEquals(0, sweep(p).size(), "nothing queued");
            j.assertBuildStatusSuccess(p.getBuildByNumber(1));
        });
    }

    @Test
    void aFastDurabilityBuildThatPassedIsNotRetriedEither() throws Throwable {
        crashWhileEnding("echo 'fine'", false);
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertEquals(0, sweep(p).size(), "nothing queued");
            j.assertBuildStatusSuccess(p.getBuildByNumber(1));
        });
    }

    @Test
    void aNeverRetryPatternStillCountsWhenTheStepsAreLost() throws Throwable {
        BuildRetryJobProperty retry = retry(2);
        retry.setNeverRetryPatterns(List.of("COMPILATION ERROR"));
        retry.setRegexpScope("failedStages");
        crashWhileRunning(retry, "stage('Build') {\necho 'COMPILATION ERROR'\n" + RUNNING + "\n}");
        Files.writeString(home.toPath().resolve("jobs/p/builds/1/log"), "half a line", StandardOpenOption.APPEND);
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertEquals(0, sweep(p).size(), "nothing queued");
            WorkflowRun run = p.getBuildByNumber(1);
            String reason = run.getAction(DecidedAction.class).getDecision().getReason();
            assertTrue(reason.startsWith("never-retry-matched: pattern #1"), reason);
            assertTrue(run.getLog(100).contains("half a line"), "the crash's half line stays a line of its own");
        });
    }

    @Test
    void aSecondCrashBeforeTheQueueIsSavedDoesNotLoseTheRetry() throws Throwable {
        crashWhileRunning(retry(2), RUNNING);
        sessions.then(j -> {
            copyWhen = "queuing";
            assertEquals(1, sweep(job(j)).size(), "queued, but Jenkins dies before it saves the queue");
        });
        copyWhen = null;
        putBack();
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertEquals(0, j.jenkins.getQueue().getItems(p).size(), "the crash lost the queued retry");
            assertEquals(1, sweep(p).size(), "queued by the next startup");
        });
    }

    @Test
    void turningRetriesOffWhileTheStartupCheckRunsStopsTheRest() throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = job(j, retry(2), RUNNING);
            WorkflowRun first = p.scheduleBuild2(0).waitForStart();
            WorkflowRun second = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("Sleeping for", first);
            j.waitForMessage("Sleeping for", second);
            copyHome();
        });
        putBack();
        sessions.then(j -> {
            WorkflowJob p = job(j);
            turnOffWhenQueued = true;
            sweep(p);
            assertNotNull(p.getBuildByNumber(1).getAction(DecidedAction.class), "decided while retries were on");
            assertNull(p.getBuildByNumber(2).getAction(DecidedAction.class), "left alone once they were off");
            assertNull(p.getBuildByNumber(2).getAction(AwaitingDecisionAction.class), "and not found again later");
        });
    }

    @Test
    void aRetryQueuedRightBeforeTheCrashIsNotQueuedAgain() throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = job(j, retry(2), "error 'boom'");
            j.waitForCompletion(p.scheduleBuild2(0).waitForStart());
            WorkflowRun run = p.getBuildByNumber(1);
            // What the disk holds when Jenkins dies after the queue was saved and before the build was.
            run.removeActions(DecidedAction.class);
            run.removeActions(RetryScheduledAction.class);
            run.save();
        });
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertEquals(1, sweep(p).size(), "only the retry that waited already");
            j.assertLogContains("its retry was already queued before the restart", p.getBuildByNumber(1));
            assertNotNull(p.getBuildByNumber(1).getAction(RetryScheduledAction.class), "marked again");
            j.jenkins.getQueue().clear();
            assertEquals(0, sweep(p).size(), "the marker alone stops a second look");
            assertNull(p.getBuildByNumber(1).getAction(DecidedAction.class), "and it is left alone");

            p.getBuildByNumber(1).removeActions(RetryScheduledAction.class);
            j.waitForCompletion(
                    p.scheduleBuild2(0, new BuildRetryAction(1, 2, 1)).waitForStart());
            j.jenkins.getQueue().clear();
            assertEquals(0, sweep(p).size(), "its retry ran already");
        });
    }

    @Test
    void aBuildPastItsPointOfNoReturnIsNotRetried() throws Throwable {
        crashWhileRunning(retry(2), "buildRetryPointOfNoReturn 'deployed'\n" + RUNNING);
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertEquals(0, sweep(p).size(), "nothing queued");
            assertEquals(
                    "point-of-no-return: deployed",
                    p.getBuildByNumber(1)
                            .getAction(DecidedAction.class)
                            .getDecision()
                            .getReason(),
                    "reason");
            DecidedAction decided = p.getBuildByNumber(1).getAction(DecidedAction.class);
            sweep(p);
            assertEquals(List.of(decided), p.getBuildByNumber(1).getActions(DecidedAction.class), "decided once");
        });
    }

    @Test
    void aRetryCutOffAgainEndsTheChain() throws Throwable {
        crashWhileRunning(
                retry(0),
                "currentBuild.result = 'FAILURE'\nbuildRetryDecision()\n" + RUNNING,
                new BuildRetryAction(1, 0, 7, true, 7, "FAILURE", null, true));
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertEquals(0, sweep(p).size(), "nothing queued");
            assertEquals(
                    "cut-off-again",
                    p.getBuildByNumber(1)
                            .getAction(DecidedAction.class)
                            .getDecision()
                            .getReason(),
                    "reason");
        });
    }

    @Test
    void aBuildAnotherPluginCopiedBeforeTheRestartIsLeftToTheCopy() throws Throwable {
        crashWhileRunning(retry(2), RUNNING, new CauseAction(new Cause.RemoteCause("host", "note")));
        sessions.then(j -> {
            WorkflowJob p = job(j);
            WorkflowRun copy = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("Sleeping for", copy);
            copy.addAction(new DuplicateCopyGuard.CopyOfAction(1));
            assertEquals(0, sweep(p).size(), "nothing queued");
            assertEquals(
                    "requeued-elsewhere",
                    p.getBuildByNumber(1).getAction(DecidedAction.class).getOutcome(),
                    "outcome");
        });
    }

    @Test
    void aCopyStillWaitingInTheQueueCountsToo() throws Throwable {
        crashWhileRunning(retry(2), RUNNING, new CauseAction(new Cause.RemoteCause("host", "note")));
        sessions.then(j -> {
            WorkflowJob p = job(j);
            p.scheduleBuild2(600);
            j.jenkins.getQueue().getItem(p).addAction(new DuplicateCopyGuard.CopyOfAction(1));
            assertEquals(1, sweep(p).size(), "only the copy");
            j.jenkins.getQueue().clear();
        });
    }

    @Test
    void aBuildCutOffBeforeItsPipelineStartedEndsAsAFailure() throws Throwable {
        crashWhileRunning(retry(2), RUNNING);
        Path xml = home.toPath().resolve("jobs/p/builds/1/build.xml");
        String early = Files.readString(xml)
                .replaceAll("(?s)<execution .*</execution>", "")
                .replaceAll("<(completed|result)>[^<]*</\\1>", "");
        Files.writeString(xml, early);
        sessions.then(j -> {
            WorkflowJob p = job(j);
            assertTrue(p.getBuildByNumber(1).isBuilding(), "Jenkins shows it as running");
            assertEquals(1, sweep(p).size(), "one retry queued");
            assertFalse(p.getBuildByNumber(1).isBuilding(), "ended");
            j.assertBuildStatus(Result.FAILURE, p.getBuildByNumber(1));
        });
    }

    @Test
    void onlyMarkedRecentBuildsAreTakenAndBothSwitchesStopIt() throws Throwable {
        crashWhileRunning(retry(2), RUNNING);
        sessions.then(j -> {
            WorkflowJob p = job(j);
            WorkflowRun run = p.getBuildByNumber(1);
            BuildRetryGlobalConfiguration c = BuildRetryGlobalConfiguration.get();
            long now = System.currentTimeMillis();

            AwaitingDecisionAction mark = run.getAction(AwaitingDecisionAction.class);
            c.setEnabled(false);
            CutOffBuilds.sweep(now);
            c.setEnabled(true);
            CutOffBuilds.sweep(now);
            assertNull(run.getAction(DecidedAction.class), "retries were off at startup");
            run.addAction(mark);

            c.setRetryCutOffBuilds(false);
            CutOffBuilds.sweep(now);
            c.setRetryCutOffBuilds(true);
            CutOffBuilds.sweep(now);
            assertNull(run.getAction(DecidedAction.class), "cut-off retries were off at startup");
            run.addAction(mark);

            CutOffBuilds.sweep(now, run.getStartTimeInMillis() + TimeUnit.HOURS.toMillis(24));
            assertNull(run.getAction(DecidedAction.class), "24 hours old");

            CutOffBuilds.sweep(run.getStartTimeInMillis());
            assertNull(run.getAction(DecidedAction.class), "started after Jenkins did");

            run.removeAction(mark);
            CutOffBuilds.sweep(now);
            assertNull(run.getAction(DecidedAction.class), "no mark");
            run.addAction(mark);

            CutOffBuilds.sweep(now, run.getStartTimeInMillis() + TimeUnit.HOURS.toMillis(24) - 1);
            assertNotNull(run.getAction(DecidedAction.class), "marked, recent and both switches on");
        });
    }

    @Test
    void aBuildThatEndsWithoutADecisionLosesItsMark() throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = job(j, retry(2), "echo 'here'\nsleep 2");
            WorkflowRun off = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("here", off);
            assertNotNull(off.getAction(AwaitingDecisionAction.class), "marked as it starts");
            BuildRetryGlobalConfiguration.get().setEnabled(false);
            j.waitForCompletion(off);
            assertNull(off.getAction(AwaitingDecisionAction.class), "ended while retries were off");
            BuildRetryGlobalConfiguration.get().setEnabled(true);

            WorkflowRun lost = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("here", lost);
            p.removeProperty(BuildRetryJobProperty.class);
            j.waitForCompletion(lost);
            assertNull(lost.getAction(AwaitingDecisionAction.class), "the job lost buildRetry");
        });
    }

    @Test
    void theBuildThatSetsBuildRetryItselfIsMarked() throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = j.createProject(WorkflowJob.class, "first");
            p.setDefinition(new CpsFlowDefinition("properties([buildRetry(maxSchedule: 1)])\n" + RUNNING, true));
            WorkflowRun run = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("Sleeping for", run);
            for (int i = 0; i < 100 && run.getAction(AwaitingDecisionAction.class) == null; i++) {
                Thread.sleep(100);
            }
            assertNotNull(run.getAction(AwaitingDecisionAction.class), "marked once the job has buildRetry");
            assertTrue(
                    FileUtils.readFileToString(new File(run.getRootDir(), "build.xml"), "UTF-8")
                            .contains("AwaitingDecisionAction"),
                    "saved");
        });
    }

    @Test
    void aResumedBuildIsLeftToEndByItself() throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = job(j, retry(2), RUNNING);
            j.waitForMessage("Sleeping for", p.scheduleBuild2(0).waitForStart());
        });
        sessions.then(j -> {
            WorkflowJob p = job(j);
            WorkflowRun run = p.getBuildByNumber(1);
            j.waitForMessage("Resuming build", run);
            assertEquals(0, sweep(p).size(), "nothing queued");
            assertNull(run.getAction(DecidedAction.class), "still running");
            run.doKill();
            assertFalse(run.isInProgress(), "ended");
        });
    }

    @Test
    void aBuildJenkinsLoadsButCannotResumeCountsAsCutOff() throws Throwable {
        sessions.then(j -> {
            WorkflowJob p = job(j, retry(0), RUNNING);
            p.removeProperty(DurabilityHintJobProperty.class);
            WorkflowRun run = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("Sleeping for", run);
            copyHome();
        });
        putBack();
        Files.write(home.toPath().resolve("jobs/p/builds/1/program.dat"), new byte[] {1, 2, 3});
        sessions.then(j -> {
            WorkflowJob p = job(j);
            WorkflowRun run = p.getBuildByNumber(1);
            j.waitForMessage("Finished: FAILURE", run);
            j.assertLogContains("[Build Retry] FAILURE → retry 1/unlimited", run);
            j.assertLogNotContains("a controller restart cut this build off", run);
            List<Queue.Item> items = j.jenkins.getQueue().getItems(p);
            assertEquals(1, items.size(), "retried when the build ends, without the sweep");
            assertTrue(items.get(0).getAction(BuildRetryAction.class).isAfterCutOff(), "counted as cut off");
        });
    }
}
