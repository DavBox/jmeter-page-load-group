/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.davbox.jmeter.pageloadgroup;

import com.blazemeter.jmeter.http2.control.HTTP2Controller;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import org.apache.jmeter.control.TransactionSampler;
import org.apache.jmeter.samplers.SampleEvent;
import org.apache.jmeter.samplers.SampleListener;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.samplers.Sampler;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.ThreadListener;
import org.apache.jmeter.threads.AbstractThreadGroup;
import org.apache.jmeter.threads.JMeterContext;
import org.apache.jmeter.threads.JMeterVariables;
import org.apache.jmeter.threads.ListenerNotifier;
import org.apache.jorphan.collections.HashTree;
import org.apache.jorphan.collections.HashTreeTraverser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Page Load Group: runs its direct {@code bzm - HTTP Sampler} children in parallel, like a browser
 * loading a page, and reports both the page and each request.
 *
 * <p>Dispatching, the concurrency cap and the end-of-test hold are the BlazeMeter HTTP Plugin's own:
 * this class extends its {@code bzm - HTTP Async Controller}. What differs is reporting:
 *
 * <ul>
 *   <li>every request is reported as its own top-level sample, never nested inside a parent, so
 *       tools that ignore sub-results (OctoPerf, many backend listeners) still see each one;</li>
 *   <li>once the group is over, one extra sample named after this controller is reported. By
 *       default it is timed from the first request being sent to the last response arriving, as a
 *       browser times a page load; the {@linkplain GroupTiming#SLOWEST_REQUEST slowest request}
 *       timing reports the slowest request's own response time instead.</li>
 * </ul>
 *
 * <p>The page sample is flagged as a transaction, like a JMeter Transaction Controller's, and
 * carries the same "Number of samples in transaction" response message, so the JMeter dashboard
 * and summariser treat it as a transaction rather than as one more request.
 *
 * <p>The end of a thread can leave a group incomplete: before the controller has had another turn,
 * or by "Stop Test Now" interrupting it. Such a group is reported only if every direct request was
 * sent and answered, or if a failure in it is what stopped the thread or the test. Otherwise it was
 * cut short, and it is not reported, since its time would describe only part of it.
 */
public class PageLoadGroupController extends HTTP2Controller implements ThreadListener {

  private static final long serialVersionUID = 1L;
  private static final Logger LOG = LoggerFactory.getLogger(PageLoadGroupController.class);

  /** Same prefix as JMeter's TransactionController, which the dashboard keys on. */
  static final String TRANSACTION_MESSAGE_PREFIX = "Number of samples in transaction : ";

  /** Stored setting: a {@link GroupTiming} name. */
  public static final String GROUP_TIMING = "PageLoadGroup.timing";

  /** The BlazeMeter controller's limit, which it reads as a number while the test runs. */
  private static final String MAX_PARALLEL =
      "blazemeter.http.controller.maxConcurrentAsyncInController";

  private static final String MAX_PARALLEL_LEGACY =
      "http2AsyncController.maxConcurrentAsyncInController";

  private static final ListenerNotifier NOTIFIER = new ListenerNotifier();

  private transient GroupSpan span = new GroupSpan();
  /** The request handed to JMeter on the last controller turn; null outside a group. */
  private transient Sampler handedOut;
  /**
   * The latest sample at the last look, so that none is counted twice. Weak, so that a response is
   * not kept in memory until the next pass of the group.
   */
  private transient WeakReference<SampleResult> lastSeen;
  private transient String lastChildThreadName;
  private transient int lastChildGroupThreads;
  private transient int lastChildAllThreads;
  /** The thread's variables, and the listeners that cover this controller: kept for reporting. */
  private transient JMeterVariables variables;
  private transient List<SampleListener> listeners;

  public PageLoadGroupController() {
    super();
  }

  public GroupTiming getGroupTiming() {
    return GroupTiming.fromProperty(getPropertyAsString(GROUP_TIMING, null));
  }

  public void setGroupTiming(GroupTiming timing) {
    // The default is not stored, so scripts saved without the setting stay unchanged.
    if (timing == null || timing == GroupTiming.FIRST_SENT_TO_LAST_RECEIVED) {
      removeProperty(GROUP_TIMING);
    } else {
      setProperty(GROUP_TIMING, timing.name());
    }
  }

  /** The limit as stored: a number, or a variable or function such as {@code ${__P(parallel)}}. */
  public String getMaxParallelText() {
    String text = getPropertyAsString(MAX_PARALLEL, getPropertyAsString(MAX_PARALLEL_LEGACY));
    return text.isEmpty() ? String.valueOf(getDefaultMaxConcurrentAsyncInController()) : text;
  }

  /**
   * Stores the limit. A variable or function is kept as typed, for JMeter to evaluate when the test
   * runs; anything else that is not a number means the default.
   */
  public void setMaxParallelText(String text) {
    String value = text.trim();
    if (value.contains("${")) {
      removeProperty(MAX_PARALLEL_LEGACY);
      setProperty(MAX_PARALLEL, value);
      return;
    }
    int limit;
    try {
      limit = Math.max(1, Integer.parseInt(value));
    } catch (NumberFormatException e) {
      limit = getDefaultMaxConcurrentAsyncInController();
    }
    setMaxConcurrentAsyncInController(limit);
  }

  // ---------------------------------------------------------------------------------------------
  // Always flat: the children are never nested inside a parent sample.
  // ---------------------------------------------------------------------------------------------

  @Override
  public boolean isGenerateParentSample() {
    return false;
  }

  @Override
  public void setGenerateParentSample(boolean generateParent) {
    // Flat reporting is the point of this controller.
  }

  @Override
  public boolean isGenerateControllerSample() {
    return false;
  }

  @Override
  public void setGenerateControllerSample(boolean enabled) {
    // Flat reporting is the point of this controller.
  }

  // ---------------------------------------------------------------------------------------------
  // Collecting the children
  // ---------------------------------------------------------------------------------------------

  /**
   * Hands out the next request, after counting the one handed out on the previous turn.
   *
   * <p>The samples are read from the thread context rather than received as a sample listener:
   * directly under a Transaction Controller with "Generate parent sample", JMeter does not pass the
   * requests' samples to a listener that also receives the transaction's, as this controller does.
   */
  @Override
  public Sampler next() {
    collectLastSample();
    Sampler next = super.next();
    handedOut = requestOf(next);
    return next;
  }

  /** The request JMeter samples for what a controller hands out, or null for none. */
  private static Sampler requestOf(Sampler sampler) {
    // A nested Transaction Controller with a parent sample wraps its requests.
    return sampler instanceof TransactionSampler
        ? requestOf(((TransactionSampler) sampler).getSubSampler())
        : sampler;
  }

  /**
   * Adds the sample JMeter has just taken to the group, if it is one of the group's. It is read after
   * the sample's post-processors and assertions have run, so its success flag reflects the
   * assertions.
   */
  private void collectLastSample() {
    JMeterContext context = getThreadContext();
    SampleResult result = context.getPreviousResult();
    if (result == null || (lastSeen != null && lastSeen.get() == result)) {
      return; // nothing sampled since the last look: a request was only sent
    }
    lastSeen = new WeakReference<>(result);
    Sampler sampled = context.getCurrentSampler();
    if (sampled instanceof TransactionSampler) {
      // Two parent samples deep, JMeter leaves the outer transaction as the current sampler.
      sampled = context.getPreviousSampler();
    }
    if (handedOut == null || sampled != handedOut || result.isIgnore()) {
      return;
    }
    span().add(result);
    lastChildThreadName = result.getThreadName();
    lastChildGroupThreads = result.getGroupThreads();
    lastChildAllThreads = result.getAllThreads();
    // JMeter empties the context before it reports a thread as finished: keep what reporting needs.
    variables = context.getVariables();
    if (listeners == null) {
      listeners = listenersInScope(context.getThread().getTestTree());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Reporting the group
  // ---------------------------------------------------------------------------------------------

  /**
   * Called once the controller has run out of children for this pass (normal end), and from
   * {@link #triggerEndOfLoop()} when an error or a logical action ends the iteration early. Either
   * way, what has been collected is reported: an iteration cut short by a failed request reports a
   * failed group, like JMeter's own Transaction Controller does.
   *
   * <p>"Stop" and "Stop Test Now" interrupt the thread. BlazeMeter then gives up on the requests in
   * flight and the controller runs out of children early, so that group may be incomplete.
   */
  @Override
  protected void reInitialize() {
    collectLastSample();
    if (Thread.currentThread().isInterrupted()) {
      reportUnlessCutShort("interrupted");
    } else {
      reportGroup("end of group");
    }
    resetSpan();
    super.reInitialize();
  }

  @Override
  public void threadStarted() {
    // nothing to set up
  }

  /** A thread can end without giving the controller another turn, leaving a group unreported. */
  @Override
  public void threadFinished() {
    reportUnlessCutShort("thread finished");
  }

  /**
   * Reports a group that may have been left incomplete only if nothing is missing from it: every
   * direct request was answered, or it failed and that failure is what stopped the thread.
   */
  private void reportUnlessCutShort(String reason) {
    GroupSpan current = span();
    if (current.isEmpty()) {
      return;
    }
    int expected = expectedDirectRequests();
    boolean complete = expected > 0 && current.count() >= expected;
    boolean stoppedByFailure =
        current.failures() > 0 && (errorsStopTheThread() || current.stopRequested());
    if (complete || stoppedByFailure) {
      reportGroup(reason);
    } else {
      LOG.debug("Not reporting group '{}': cut short by the end of the test ({} of {} requests)",
          getName(), current.count(), expected < 0 ? "?" : expected);
      resetSpan();
    }
  }

  /** Whether the thread group is set to stop the thread or the test on a failed sample. */
  private boolean errorsStopTheThread() {
    AbstractThreadGroup group = getThreadContext().getThreadGroup();
    return group != null
        && (group.getOnErrorStopThread()
            || group.getOnErrorStopTest()
            || group.getOnErrorStopTestNow());
  }

  /**
   * The number of direct sampler children, or -1 when the group holds nested controllers, whose
   * number of samples cannot be known in advance.
   */
  private int expectedDirectRequests() {
    int samplers = 0;
    for (TestElement child : getSubControllers()) {
      if (child instanceof Sampler) {
        samplers++;
      } else {
        return -1;
      }
    }
    return samplers;
  }

  private void reportGroup(String reason) {
    GroupSpan current = span();
    if (current.isEmpty()) {
      return;
    }
    SampleResult group = current.toSampleResult(getName(), getGroupTiming());
    group.setThreadName(lastChildThreadName);
    group.setGroupThreads(lastChildGroupThreads);
    group.setAllThreads(lastChildAllThreads);
    resetSpan();
    JMeterContext context = getThreadContext();
    String threadGroupName =
        context.getThreadGroup() == null ? "" : context.getThreadGroup().getName();
    SampleEvent event = new SampleEvent(group, threadGroupName, variables, true);
    LOG.debug("Reporting group '{}' ({}): {} ms over {} request(s)", getName(), reason,
        group.getTime(), current.count());
    NOTIFIER.notifyListeners(event, listeners);
  }

  /**
   * The listeners that cover this controller: those at its level and above, and those directly under
   * it, but none that belongs to just one of its requests.
   */
  private List<SampleListener> listenersInScope(HashTree tree) {
    ListenersInScope search = new ListenersInScope(tree, this);
    tree.traverse(search);
    return search.found;
  }

  /** Transient fields are null after deserialization; clones go through the constructor. */
  private GroupSpan span() {
    if (span == null) {
      span = new GroupSpan();
    }
    return span;
  }

  private void resetSpan() {
    span = new GroupSpan();
    handedOut = null;
  }

  @Override
  public Object clone() {
    PageLoadGroupController clone = (PageLoadGroupController) super.clone();
    clone.span = new GroupSpan();
    return clone;
  }

  /** Finds the sample listeners in scope of one controller, the way JMeter scopes them. */
  private static final class ListenersInScope implements HashTreeTraverser {

    private final HashTree tree;
    private final Object controller;
    private final LinkedList<Object> path = new LinkedList<>();
    private final List<SampleListener> found = new ArrayList<>();

    ListenersInScope(HashTree tree, Object controller) {
      this.tree = tree;
      this.controller = controller;
    }

    @Override
    public void addNode(Object node, HashTree subTree) {
      path.add(node);
    }

    @Override
    public void subtractNode() {
      if (path.getLast() == controller) {
        for (int level = path.size(); level > 0; level--) {
          for (Object item : tree.list(path.subList(0, level))) {
            if (item instanceof SampleListener) {
              found.add((SampleListener) item);
            }
          }
        }
      }
      path.removeLast();
    }

    @Override
    public void processPath() {
      // nothing to do at a leaf
    }
  }
}
