package io.jenkins.plugins.pipelinebuildretry;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.XmlFile;
import hudson.model.Saveable;
import hudson.model.TaskListener;
import hudson.model.listeners.ItemListener;
import hudson.model.listeners.RunListener;
import hudson.model.listeners.SaveableListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/** Marks running builds, and after a restart decides for the marked ones that ended without a decision. */
@Restricted(NoExternalUse.class)
public final class CutOffBuilds {

    static final long MAX_AGE_MS = TimeUnit.HOURS.toMillis(24);
    private static final long STARTUP_DELAY_SECONDS = 30;
    private static final Logger LOGGER = Logger.getLogger(CutOffBuilds.class.getName());

    private CutOffBuilds() {}

    private static boolean mark(WorkflowRun run) {
        if (run.getParent().getProperty(BuildRetryJobProperty.class) == null
                || run.getAction(AwaitingDecisionAction.class) != null) {
            return false;
        }
        run.addAction(new AwaitingDecisionAction());
        return true;
    }

    // Only builds already in memory: a running one always is, and a job save must not load the history.
    static void markRunning(WorkflowJob job) {
        for (WorkflowRun run : new ArrayList<>(
                job.getLazyBuildMixIn()._getRuns().getLoadedBuilds().values())) {
            if (run.isInProgress() && mark(run)) {
                save(run);
            }
        }
    }

    // Found while this was off: turning it on later must not bring the build back.
    private static void unmark(WorkflowRun run) {
        run.removeActions(AwaitingDecisionAction.class);
        save(run);
    }

    private static void save(WorkflowRun run) {
        try {
            run.save();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not save " + run, e);
        }
    }

    /** Decides for every marked, undecided build of the last 24 hours that started before this time. */
    static void sweep(long startedBefore) {
        sweep(startedBefore, System.currentTimeMillis());
    }

    static void sweep(long startedBefore, long now) {
        BuildRetryGlobalConfiguration c = BuildRetryGlobalConfiguration.get();
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            for (WorkflowJob job : Jenkins.get().allItems(WorkflowJob.class)) {
                if (job.getProperty(BuildRetryJobProperty.class) == null) {
                    continue;
                }
                try {
                    for (WorkflowRun run : cutOff(job, startedBefore, now - MAX_AGE_MS)) {
                        // Asked for each build: a log scan takes time, and the off switch must stop the rest.
                        if (c.isEnabled() && c.isRetryCutOffBuilds()) {
                            BuildRetryListener.completeCutOff(run);
                        } else {
                            unmark(run);
                        }
                    }
                } catch (RuntimeException | LinkageError e) {
                    LOGGER.log(Level.WARNING, "Could not check " + job.getFullName() + " for cut-off builds", e);
                }
            }
        }
    }

    // Oldest first, so retries queue in the order the builds ran.
    private static List<WorkflowRun> cutOff(WorkflowJob job, long startedBefore, long oldest) {
        List<WorkflowRun> found = new ArrayList<>();
        for (WorkflowRun run = job.getLastBuild();
                run != null && run.getStartTimeInMillis() > oldest;
                run = run.getPreviousBuild()) {
            if (run.getStartTimeInMillis() < startedBefore
                    && run.getAction(AwaitingDecisionAction.class) != null
                    && run.getAction(DecidedAction.class) == null
                    && run.getAction(RetryScheduledAction.class) == null
                    && !run.isInProgress()) {
                found.add(0, run);
            }
        }
        return found;
    }

    /** Marks a build as it starts; Jenkins saves the build right after. */
    @Extension
    @Restricted(NoExternalUse.class)
    public static class Started extends RunListener<WorkflowRun> {
        @Override
        public void onStarted(WorkflowRun run, @NonNull TaskListener listener) {
            mark(run);
        }
    }

    /** Marks the running build whose own Jenkinsfile gives the job its buildRetry. */
    @Extension
    @Restricted(NoExternalUse.class)
    public static class Saves extends SaveableListener {
        @Override
        public void onChange(Saveable o, XmlFile file) {
            if (o instanceof WorkflowJob job && job.getProperty(BuildRetryJobProperty.class) != null) {
                // Not on this thread: it may hold the job's lock, and saving a build takes the build's.
                Timer.get().execute(() -> markRunning(job));
            }
        }
    }

    /** Runs the sweep once after startup, when Jenkins has resumed or failed the builds it was running. */
    @Extension
    @Restricted(NoExternalUse.class)
    public static class Startup extends ItemListener {
        @Override
        public void onLoaded() {
            long now = System.currentTimeMillis();
            Timer.get().schedule(() -> sweep(now), STARTUP_DELAY_SECONDS, TimeUnit.SECONDS);
        }
    }
}
