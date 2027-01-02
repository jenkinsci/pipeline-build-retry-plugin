package io.jenkins.plugins.pipelinebuildretry;

import hudson.Util;
import java.io.File;
import java.io.IOException;
import org.jvnet.hudson.test.JenkinsRule;

/** Deletes the workspaces of tests that run a {@code sh} step. */
public final class ShellWorkspaces {

    private static final long TIMEOUT_MS = 30_000;

    private ShellWorkspaces() {}

    /** Deletes the controller's workspaces, waiting for the shell that may still run in them. */
    public static void delete(JenkinsRule j) throws Exception {
        File workspaces = new File(j.jenkins.getRootDir(), "workspace");
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (true) {
            try {
                Util.deleteRecursive(workspaces);
                return;
            } catch (IOException e) {
                if (System.currentTimeMillis() > deadline) {
                    throw e;
                }
                Thread.sleep(250);
            }
        }
    }
}
