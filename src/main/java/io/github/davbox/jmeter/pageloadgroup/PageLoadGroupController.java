/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.davbox.jmeter.pageloadgroup;

import com.blazemeter.jmeter.http2.control.HTTP2Controller;
import java.util.List;
import org.apache.jmeter.samplers.SampleEvent;
import org.apache.jmeter.samplers.SampleListener;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.samplers.Sampler;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.ThreadListener;
import org.apache.jmeter.threads.JMeterContext;
import org.apache.jmeter.threads.JMeterThread;
import org.apache.jmeter.threads.ListenerNotifier;
import org.apache.jmeter.threads.SamplePackage;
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
 * <p>When the test schedule ends a thread right after the last response of a group, there is no
 * further controller turn to report the group on; it is then reported when the thread finishes,
 * provided every direct request of the group was sent and answered. A group the end of the test cut
 * short is not reported, since its time would describe only part of it.
 */
public class PageLoadGroupController extends HTTP2Controller implements ThreadListener {

  private static final long serialVersionUID = 1L;
  private static final Logger LOG = LoggerFactory.getLogger(PageLoadGroupController.class);

  /** Same prefix as JMeter's TransactionController, which the dashboard keys on. */
  static final String TRANSACTION_MESSAGE_PREFIX = "Number of samples in transaction : ";

  /** Stored setting: a {@link GroupTiming} name. */
  public static final String GROUP_TIMING = "PageLoadGroup.timing";

  private static final ListenerNotifier NOTIFIER = new ListenerNotifier();

  private transient GroupSpan span = new GroupSpan();
  private transient List<SampleListener> lastChildListeners;
  private transient String lastChildThreadName;
  private transient int lastChildGroupThreads;
  private transient int lastChildAllThreads;
  /** True while this controller reports its own group sample, so it does not count it. */
  private transient boolean reportingGroup;
  /**
   * True from the turn this controller hands out its first sampler until the group is reported.
   * JMeter scopes a listener to every sampler at its level and below, so a controller that is a
   * SampleListener is also told about its siblings' samples; only samples taken while this
   * controller is the one running belong to the group.
   */
  private transient boolean active;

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
   * JMeter notifies this controller of every sample under it, after the sample's post-processors
   * and assertions have run, so the success flag already reflects the assertions.
   */
  @Override
  public Sampler next() {
    Sampler next = super.next();
    if (next != null) {
      active = true;
    }
    return next;
  }

  @Override
  public void sampleOccurred(SampleEvent event) {
    super.sampleOccurred(event);
    if (!active || reportingGroup || event.isTransactionSampleEvent()) {
      return; // our own group sample, or a nested transaction whose requests are counted already
    }
    SampleResult result = event.getResult();
    if (result == null) {
      return;
    }
    span().add(result);
    lastChildThreadName = result.getThreadName();
    lastChildGroupThreads = result.getGroupThreads();
    lastChildAllThreads = result.getAllThreads();
    SamplePackage pack = currentSamplePackage();
    if (pack != null) {
      lastChildListeners = pack.getSampleListeners();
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
   */
  @Override
  protected void reInitialize() {
    reportGroup("end of group");
    resetSpan();
    super.reInitialize();
  }

  @Override
  public void threadStarted() {
    // nothing to set up
  }

  /**
   * The test schedule stops a thread right after a sample, without another controller turn. If the
   * group's last response was that sample, the group is complete but unreported: report it now.
   */
  @Override
  public void threadFinished() {
    GroupSpan current = span();
    if (current.isEmpty()) {
      return;
    }
    int expected = expectedDirectRequests();
    if (expected > 0 && current.count() >= expected) {
      reportGroup("thread finished");
    } else {
      LOG.debug("Not reporting group '{}': cut short by the end of the test ({} of {} requests)",
          getName(), current.count(), expected < 0 ? "?" : expected);
      resetSpan();
    }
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
    List<SampleListener> listeners = lastChildListeners;
    SampleResult group = current.toSampleResult(getName(), getGroupTiming());
    group.setThreadName(lastChildThreadName);
    group.setGroupThreads(lastChildGroupThreads);
    group.setAllThreads(lastChildAllThreads);
    resetSpan();
    if (listeners == null) {
      LOG.warn("No listeners captured for group '{}'; group sample not reported", getName());
      return;
    }
    JMeterContext context = getThreadContext();
    String threadGroupName =
        context.getThreadGroup() == null ? "" : context.getThreadGroup().getName();
    SampleEvent event = new SampleEvent(group, threadGroupName, context.getVariables(), true);
    LOG.debug("Reporting group '{}' ({}): {} ms over {} request(s)", getName(), reason,
        group.getTime(), current.count());
    reportingGroup = true;
    try {
      NOTIFIER.notifyListeners(event, listeners);
    } finally {
      reportingGroup = false;
    }
  }

  private SamplePackage currentSamplePackage() {
    Object pack = getThreadContext().getVariables().getObject(JMeterThread.PACKAGE_OBJECT);
    return pack instanceof SamplePackage ? (SamplePackage) pack : null;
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
    lastChildListeners = null;
    active = false;
  }

  @Override
  public Object clone() {
    PageLoadGroupController clone = (PageLoadGroupController) super.clone();
    clone.span = new GroupSpan();
    return clone;
  }
}
