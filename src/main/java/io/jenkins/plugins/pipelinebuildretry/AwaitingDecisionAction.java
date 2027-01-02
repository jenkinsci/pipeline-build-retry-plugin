package io.jenkins.plugins.pipelinebuildretry;

import hudson.model.InvisibleAction;

/** Marks a build that ran under buildRetry, so a restart that cuts it off can tell it from an old build. */
public class AwaitingDecisionAction extends InvisibleAction {}
