package com.cloudbees.jenkins.plugins.sshagent;

import com.cloudbees.jenkins.plugins.sshcredentials.SSHUserPrivateKey;
import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.Functions;
import hudson.Launcher;
import hudson.model.Fingerprint;
import hudson.model.Result;
import hudson.slaves.DumbSlave;
import hudson.util.StreamTaskListener;
import java.io.IOException;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsFlowExecution;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.core.IsIterableContaining.hasItem;
import static org.hamcrest.core.IsNull.notNullValue;
import static org.hamcrest.core.IsNull.nullValue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.jenkinsci.plugins.docker.workflow.client.DockerClient;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class SSHAgentStepWorkflowTest extends SSHAgentBase {

    @RegisterExtension
    private final JenkinsSessionExtension story = new JenkinsSessionExtension();

    @SuppressWarnings("unused")
    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @Test
    void sshAgentAvailable() throws Throwable {
        story.then(j -> {
                startMockSSHServer();

                List<String> credentialIds = new ArrayList<>();
                credentialIds.add(CREDENTIAL_ID);

                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                        new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "sshAgentAvailable");
                job.setDefinition(new CpsFlowDefinition(""
                        + "node('" + j.createSlave().getNodeName() + "') {\n"
                        + "  sshagent (credentials: ['" + CREDENTIAL_ID + "']) {\n"
                        + "    sh 'ls -l $SSH_AUTH_SOCK && ssh -o StrictHostKeyChecking=no -p " + getAssignedPort() + " -v -l cloudbees " + SSH_SERVER_HOST + "'\n"
                        + "  }\n"
                        + "}\n", true)
                );
                j.assertBuildStatusSuccess(job.scheduleBuild2(0));

                stopMockSSHServer();
            }
        );
    }

    /**
     * Verifies that a failed {@code ssh-agent -k} during teardown does not fail an otherwise
     * successful build. The build stops the agent from inside the block, so the automatic teardown
     * finds it already gone; with best-effort teardown the build still succeeds and the failure is
     * only logged (JENKINS-43716).
     */
    @Test
    void teardownDoesNotFailBuildWhenAgentAlreadyStopped() throws Throwable {
        story.then(j -> {
                List<String> credentialIds = new ArrayList<>();
                credentialIds.add(CREDENTIAL_ID);

                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                        new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "teardownBestEffort");
                job.setDefinition(new CpsFlowDefinition(""
                        + "node('" + j.createSlave().getNodeName() + "') {\n"
                        + "  sshagent (credentials: ['" + CREDENTIAL_ID + "']) {\n"
                        + "    sh 'ssh-agent -k'\n"
                        + "  }\n"
                        + "}\n", true)
                );
                // The build must still succeed even though the agent was already killed inside the
                // block. Whether teardown's own ssh-agent -k reports a failure depends on whether the
                // environment reaps the orphaned agent process (an init running as PID 1); with no
                // reaper the stale PID lingers and the kill reports success instead. So we only assert
                // that the build is not failed, not on the teardown message.
                j.assertBuildStatusSuccess(job.scheduleBuild2(0));
            }
        );
    }

    /**
     * Verifies that the optional usernameVariable exposes the credential's SSH username inside the
     * block, so it can be passed to {@code ssh -l} (JENKINS-45312).
     */
    @Test
    void exposesCredentialUsernameViaUsernameVariable() throws Throwable {
        story.then(j -> {
                List<String> credentialIds = new ArrayList<>();
                credentialIds.add(CREDENTIAL_ID);

                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                        new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "usernameVariable");
                job.setDefinition(new CpsFlowDefinition(""
                        + "node('" + j.createSlave().getNodeName() + "') {\n"
                        + "  sshagent (credentials: ['" + CREDENTIAL_ID + "'], usernameVariable: 'SSH_USER') {\n"
                        + "    sh 'echo user=$SSH_USER'\n"
                        + "  }\n"
                        + "}\n", true)
                );
                WorkflowRun run = j.assertBuildStatusSuccess(job.scheduleBuild2(0));
                j.assertLogContains("user=cloudbees", run);
            }
        );
    }

    /**
     * This test verifies:
     *
     * 1. The Job is executed successfully
     * 2. SSH_AUTH_SOCK is available before and after Jenkins was restarted
     * 3. SSH_AUTH_SOCK has the same value before and after Jenkins was restarted
     *
     * The ssh-agent is a separate process that keeps running while Jenkins is restarted, and the
     * environment of the step, including the socket, is restored with the execution, so the block
     * continues to use the same agent.
     *
     * @throws Exception
     */
    @Test
    void sshAgentAvailableAfterRestart() throws Throwable {
        story.then(j -> {
                startMockSSHServer();

                List<String> credentialIds = new ArrayList<>();
                credentialIds.add(CREDENTIAL_ID);

                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                        new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "sshAgentAvailableAfterRestart");
                p.setDefinition(new CpsFlowDefinition(""
                        + "node {\n"
                        + "  sshagent (credentials: ['" + CREDENTIAL_ID + "']) {\n"
                        + "    sh 'ssh -o StrictHostKeyChecking=no -p " + getAssignedPort() + " -v -l cloudbees " + SSH_SERVER_HOST + "'\n"
                        + "    echo \"SSH Agent before restart ${env.SSH_AUTH_SOCK}\"\n"
                        + "    semaphore 'sshAgentAvailableAfterRestart'\n"
                        + "    sh 'ssh -o StrictHostKeyChecking=no -p " + getAssignedPort() + " -v -l cloudbees " + SSH_SERVER_HOST + "'\n"
                        + "    echo \"SSH Agent after restart ${env.SSH_AUTH_SOCK}\"\n"
                        + "  }\n"
                        + "}\n", true));
                // get the build going
                WorkflowRun b = p.scheduleBuild2(0).getStartCondition().get();
                CpsFlowExecution e = (CpsFlowExecution) b.getExecutionPromise().get();

                // wait until the executor gets assigned and the execution pauses
                SemaphoreStep.waitForStart("sshAgentAvailableAfterRestart/1", b);
                assertTrue(b.isBuilding(), JenkinsRule.getLog(b));
            }
        );
        story.then(j -> {
                WorkflowJob p = j.jenkins.getItemByFullName("sshAgentAvailableAfterRestart", WorkflowJob.class);
                WorkflowRun b = p.getBuildByNumber(1);

                SemaphoreStep.success("sshAgentAvailableAfterRestart/1", null);

                j.assertBuildStatusSuccess(j.waitForCompletion(b));

                // The socket path layout is an ssh-agent implementation detail and varies by platform
                // (for example macOS uses ~/.ssh/agent/s.<id>.agent.<id> rather than /tmp/ssh-XXXX/agent.<pid>),
                // so capture whatever follows the label, and compare only the paths.
                List<String> sockets = socketPathsInLog(b);
                assertEquals(2, sockets.size(), sockets.toString());
                assertEquals(sockets.get(0), sockets.get(1));
                // the agent that was started before the restart is stopped at the end of the block
                assertThat(JenkinsRule.getLog(b), containsString("[ssh-agent] Stopped."));
                stopMockSSHServer();
            }
        );

    }

    /**
     * The paths that the build printed after the labels "SSH Agent before restart" and
     * "SSH Agent after restart", in the order of the log. Only whole lines count, so that the
     * command that a shell script echoes with {@code set -x} is not counted twice.
     */
    private static List<String> socketPathsInLog(WorkflowRun b) throws IOException {
        Matcher matcher = Pattern.compile("^SSH Agent (?:before|after) restart (\\S+)$", Pattern.MULTILINE)
                .matcher(JenkinsRule.getLog(b));
        List<String> sockets = new ArrayList<>();
        while (matcher.find()) {
            sockets.add(matcher.group(1));
        }
        return sockets;
    }

    /**
     * A script that was started before Jenkins was restarted keeps using the same ssh-agent after
     * the restart. The ssh-agent is a separate process, so it is not stopped with Jenkins, and the
     * block gets the same SSH_AUTH_SOCK back, so the ssh command that runs after the restart still
     * finds the key.
     */
    @Issue("JENKINS-29810")
    @Test
    void runningScriptKeepsUsingTheAgentAfterRestart() throws Throwable {
        assumeFalse(Functions.isWindows());
        Path restarted = Files.createTempDirectory("sshagent-restart").resolve("restarted");
        story.then(j -> {
                startMockSSHServer();

                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, CREDENTIAL_ID, "cloudbees",
                        new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "runningScriptKeepsUsingTheAgentAfterRestart");
                p.setDefinition(new CpsFlowDefinition(""
                        + "node {\n"
                        + "  sshagent (credentials: ['" + CREDENTIAL_ID + "']) {\n"
                        + "    sh '''\n"
                        + "      echo \"SSH Agent before restart $SSH_AUTH_SOCK\"\n"
                        + "      ssh-add -l\n"
                        + "      echo 'script waits for the restart'\n"
                        + "      while [ ! -e '" + restarted + "' ]; do sleep 1; done\n"
                        + "      echo \"SSH Agent after restart $SSH_AUTH_SOCK\"\n"
                        + "      ssh-add -l\n"
                        + "      ssh -o StrictHostKeyChecking=no -p " + getAssignedPort() + " -v -l cloudbees " + SSH_SERVER_HOST + "\n"
                        + "    '''\n"
                        + "  }\n"
                        + "}\n", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                j.waitForMessage("script waits for the restart", b);
            }
        );
        story.then(j -> {
                WorkflowJob p = j.jenkins.getItemByFullName("runningScriptKeepsUsingTheAgentAfterRestart", WorkflowJob.class);
                WorkflowRun b = p.getBuildByNumber(1);

                // lets the script that was started before the restart continue
                Files.createFile(restarted);

                j.assertBuildStatusSuccess(j.waitForCompletion(b));

                List<String> sockets = socketPathsInLog(b);
                assertEquals(2, sockets.size(), sockets.toString());
                assertEquals(sockets.get(0), sockets.get(1));
                // the agent that was started before the restart is stopped at the end of the block
                assertThat(JenkinsRule.getLog(b), containsString("[ssh-agent] Stopped."));
                stopMockSSHServer();
            }
        );
    }

    /**
     * This test verifies that sshAgent step handles that the build agent
     * disconnects and reconnects during the step execution.
     */
    @Issue("JENKINS-59259")
    @Test
    void agentConnectionDropTest() throws Throwable {
        story.then(r -> {
            List<String> credentialIds = new ArrayList<>();
            credentialIds.add(CREDENTIAL_ID);
            SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                    new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
            SystemCredentialsProvider.getInstance().getCredentials().add(key);
            SystemCredentialsProvider.getInstance().save();

            DumbSlave agent = r.createSlave(true);
            WorkflowJob job = r.jenkins.createProject(WorkflowJob.class, "sshAgentAvailable");
            job.setDefinition(new CpsFlowDefinition(""
                    + "node('" + agent.getNodeName() + "') {\n"
                    + "  sshagent (credentials: ['" + CREDENTIAL_ID + "']) {\n"
                    + "    semaphore 'upAndRunning'\n"
                    + "  }\n"
                    + "}\n", true)
            );

            WorkflowRun run = job.scheduleBuild2(0).getStartCondition().get();

            SemaphoreStep.waitForStart("upAndRunning/1", run);

            r.disconnectSlave(agent);
            // Not JenkinsRule#waitOnline: it tails the agent log while the reconnect rotates that
            // file, which fails on Windows because a file that is open cannot be renamed there.
            agent.toComputer().connect(false).get();
            agent.toComputer().waitUntilOnline();

            SemaphoreStep.success("upAndRunning/1", null);

            r.waitForCompletion(run);
            r.assertBuildStatusSuccess(run);
        });
    }

    @Issue("JENKINS-38830")
    @Test
    void testTrackingOfCredential() throws Throwable {
        story.then(j -> {
                startMockSSHServer();

                List<String> credentialIds = new ArrayList<>();
                credentialIds.add(CREDENTIAL_ID);

                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                  new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                Fingerprint fingerprint = CredentialsProvider.getFingerprintOf(key);

                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "sshAgentAvailable");
                job.setDefinition(new CpsFlowDefinition(""
                  + "node {\n"
                  + "  sshagent (credentials: ['" + CREDENTIAL_ID + "']) {\n"
                  + "    sh 'ls -l $SSH_AUTH_SOCK && ssh -o StrictHostKeyChecking=no -p " + getAssignedPort() + " -v -l cloudbees " + SSH_SERVER_HOST + "'\n"
                  + "  }\n"
                  + "}\n", true)
                );

                assertThat("No fingerprint created until first use", fingerprint, nullValue());

                j.assertBuildStatusSuccess(job.scheduleBuild2(0));

                fingerprint = CredentialsProvider.getFingerprintOf(key);
                assertThat(fingerprint, notNullValue());
                assertThat(fingerprint.getJobs(), hasItem(is(job.getFullName())));

                stopMockSSHServer();
            }
        );
    }

    @Issue("SECURITY-704")
    @Test
    void sshAgentDocker() throws Throwable {
        assumeFalse(Functions.isWindows());
        story.then(j -> {
            // From org.jenkinsci.plugins.docker.workflow.DockerTestUtil:
            Launcher.LocalLauncher localLauncher = new Launcher.LocalLauncher(StreamTaskListener.NULL);
            try {
                assumeTrue(localLauncher.launch().cmds(DockerTool.getExecutable(null, null, null, null), "ps").start().joinWithTimeout(DockerClient.CLIENT_TIMEOUT, TimeUnit.SECONDS, localLauncher.getListener()) == 0,
                        "Docker working");
            } catch (IOException x) {
                assumeTrue(false, "have Docker installed:" + x);
            }

            List<String> credentialIds = new ArrayList<>();
            credentialIds.add(CREDENTIAL_ID);

            SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "x",
                    new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
            SystemCredentialsProvider.getInstance().getCredentials().add(key);
            SystemCredentialsProvider.getInstance().save();

            WorkflowJob job = j.createProject(WorkflowJob.class, "sshAgentDocker");
            job.setDefinition(new CpsFlowDefinition(""
                + "node('" + j.createSlave().getNodeName() + "') {\n"
                + "  withDockerContainer('kroniak/ssh-client:3.22') {\n"
                + "    sh 'ssh-agent -k || :'\n"
                + "    sshagent(credentials: ['" + CREDENTIAL_ID + "']) {\n"
                + "      sh 'env | sort'\n"
                + "    }\n"
                + "  }\n"
                + "}\n", true)
            );
            WorkflowRun b = j.buildAndAssertSuccess(job);
            j.assertLogNotContains("SSH_PASSPHRASE=cloudbees", b);
        });
    }

    @Issue("JENKINS-32104")
    @Test
    void testMissingCredential() throws Throwable {
        story.then(j -> {
                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "sshAgentAvailable");
                job.setDefinition(new CpsFlowDefinition("""
                        \
                        node {
                          sshagent (credentials: ['nonexistent']) {
                          }
                        }
                        """, true)
                );
                WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, job);
                j.assertLogContains("Could not find specified credentials", b);
            }
        );
    }

    @Test
    void testIgnoreMissing() throws Throwable {
        story.then(j -> {
                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "sshAgentAvailable");
                job.setDefinition(new CpsFlowDefinition("""
                        \
                        node {
                          sshagent (credentials: ['nonexistent'], ignoreMissing: true) {
                          }
                        }
                        """, true)
                );
                j.buildAndAssertSuccess(job);
            }
        );
    }

    @Issue("https://github.com/jenkinsci/ssh-agent-plugin/pull/292")
    @Test
    void hostKeyVerificationDoesNotOverridePreSetGitSshCommand() throws Throwable {
        assumeFalse(Functions.isWindows());
        story.then(j -> {
                List<String> credentialIds = new ArrayList<>();
                credentialIds.add(CREDENTIAL_ID);
                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                        new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "hostKeyPreSet");
                job.setDefinition(new CpsFlowDefinition(""
                        + "node('" + j.createSlave().getNodeName() + "') {\n"
                        + "  withEnv(['GIT_SSH_COMMAND=ssh -o Custom=1']) {\n"
                        + "    sshagent (credentials: ['" + CREDENTIAL_ID + "'], hostKeyVerification: true) {\n"
                        + "      sh 'echo GSC=$GIT_SSH_COMMAND'\n"
                        + "    }\n"
                        + "  }\n"
                        + "}\n", true)
                );
                WorkflowRun run = j.assertBuildStatusSuccess(job.scheduleBuild2(0));
                j.assertLogContains("GIT_SSH_COMMAND is already set", run);
                j.assertLogContains("GSC=ssh -o Custom=1", run);
            }
        );
    }

    @Issue("https://github.com/jenkinsci/ssh-agent-plugin/pull/292")
    @Test
    void hostKeyVerificationExposesGitSshCommand() throws Throwable {
        assumeFalse(Functions.isWindows());
        story.then(j -> {
                List<String> credentialIds = new ArrayList<>();
                credentialIds.add(CREDENTIAL_ID);
                SSHUserPrivateKey key = new BasicSSHUserPrivateKey(CredentialsScope.GLOBAL, credentialIds.get(0), "cloudbees",
                        new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(getPrivateKey()), "cloudbees", "test");
                SystemCredentialsProvider.getInstance().getCredentials().add(key);
                SystemCredentialsProvider.getInstance().save();

                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "hostKeyEnabled");
                job.setDefinition(new CpsFlowDefinition(""
                        + "node('" + j.createSlave().getNodeName() + "') {\n"
                        + "  sshagent (credentials: ['" + CREDENTIAL_ID + "'], hostKeyVerification: true) {\n"
                        + "    sh 'echo GSC=$GIT_SSH_COMMAND'\n"
                        + "  }\n"
                        + "}\n", true)
                );
                WorkflowRun run = j.assertBuildStatusSuccess(job.scheduleBuild2(0));
                // The command is always prefixed with "ssh " by the plugin; the exact verify options
                // come from git-client and are not asserted here to keep this independent of its version.
                j.assertLogContains("GSC=ssh ", run);
            }
        );
    }

    /**
     * Launching {@code ssh-agent} must not occupy the CPS VM thread. A stand-in {@code ssh-agent}
     * blocks until released, and a sibling {@code parallel} branch has to keep running meanwhile.
     */
    @Test
    void agentStartDoesNotBlockCpsVm(@TempDir Path tmp) throws Throwable {
        assumeFalse(Functions.isWindows());

        Path started = tmp.resolve("started");
        Path release = tmp.resolve("release");
        Path sshAgent = tmp.resolve("ssh-agent");
        Files.writeString(sshAgent, """
                #!/bin/sh
                # Teardown must not block, only the initial launch does.
                if [ "$1" = "-k" ]; then
                  exit 0
                fi
                touch '%s'
                while [ ! -f '%s' ]; do sleep 0.2; done
                echo 'SSH_AUTH_SOCK=%s; export SSH_AUTH_SOCK;'
                echo 'SSH_AGENT_PID=4242; export SSH_AGENT_PID;'
                """.formatted(started, release, tmp.resolve("agent.sock")));
        assertTrue(sshAgent.toFile().setExecutable(true));

        story.then(j -> {
                WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "agentStartDoesNotBlockCpsVm");
                job.setDefinition(new CpsFlowDefinition(""
                        + "node('" + j.createSlave().getNodeName() + "') {\n"
                        + "  parallel(\n"
                        + "    agent: {\n"
                        + "      sshagent (credentials: [], executable: '" + sshAgent + "') {\n"
                        + "        echo 'inside the block'\n"
                        + "      }\n"
                        + "    },\n"
                        + "    other: {\n"
                        + "      echo 'other branch ran'\n"
                        + "    }\n"
                        + "  )\n"
                        + "}\n", true)
                );
                WorkflowRun b = job.scheduleBuild2(0).waitForStart();

                long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
                while (!Files.exists(started) && System.nanoTime() < deadline) {
                    Thread.sleep(100);
                }
                assertTrue(Files.exists(started), "ssh-agent should have been launched");

                // Fails before the step became non-blocking: the CPS VM thread was parked in
                // ssh-agent, so the sibling branch could not reach its echo.
                j.waitForMessage("other branch ran", b);

                Files.createFile(release);
                j.assertBuildStatusSuccess(j.waitForCompletion(b));
                j.assertLogContains("inside the block", b);
            }
        );
    }

}
