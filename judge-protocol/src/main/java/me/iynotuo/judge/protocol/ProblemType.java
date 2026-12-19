package me.iynotuo.judge.protocol;

/**
 * Kind of judging performed for a problem.
 *
 * <p>{@link #STANDARD} problems compare the contestant output with the expected answer or run an
 * optional custom checker after the contestant finishes. {@link #INTERACTIVE} problems run the
 * contestant and an author supplied interactor concurrently and let them exchange data through
 * standard input/output.</p>
 */
public enum ProblemType {
    STANDARD,
    INTERACTIVE
}
