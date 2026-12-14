package me.iynotuo.judge.agent;

/**
 * Thrown when a task is cancelled while test data is being downloaded.
 *
 * <p>The server already moved the claim back to the queue; the agent must stop without reporting a
 * result or releasing the claim again.</p>
 */
public class TaskCancelledException extends RuntimeException {

    public TaskCancelledException() {
        super("task cancelled");
    }
}
