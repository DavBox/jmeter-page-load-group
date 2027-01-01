/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.davbox.jmeter.pageloadgroup;

import java.nio.charset.StandardCharsets;
import org.apache.jmeter.samplers.SampleResult;

/**
 * What one pass of a parallel group did: from the first request sent to the last response
 * received, how many requests, how many failed, and the bytes they moved.
 */
final class GroupSpan {

  private long firstStart = Long.MAX_VALUE;
  private long lastEnd = Long.MIN_VALUE;
  private int count;
  private int failures;
  private long bytes;
  private long sentBytes;
  private long slowestStart = Long.MAX_VALUE;
  private long slowestTime = -1;
  private boolean stopRequested;

  void add(SampleResult child) {
    if (child.getStartTime() > 0) {
      firstStart = Math.min(firstStart, child.getStartTime());
    }
    if (child.getEndTime() > 0) {
      lastEnd = Math.max(lastEnd, child.getEndTime());
    }
    if (child.getTime() > slowestTime) {
      slowestTime = child.getTime();
      slowestStart = child.getStartTime();
    }
    count++;
    if (!child.isSuccessful()) {
      failures++;
    }
    stopRequested |= child.isStopThread() || child.isStopTest() || child.isStopTestNow();
    bytes += child.getBytesAsLong();
    sentBytes += child.getSentBytes();
  }

  boolean isEmpty() {
    return count == 0;
  }

  int count() {
    return count;
  }

  int failures() {
    return failures;
  }

  /** Whether a request asked for the thread or the test to be stopped. */
  boolean stopRequested() {
    return stopRequested;
  }

  /** Wall-clock span of the group, never negative. */
  long elapsed() {
    if (firstStart == Long.MAX_VALUE || lastEnd == Long.MIN_VALUE || lastEnd < firstStart) {
      return 0;
    }
    return lastEnd - firstStart;
  }

  /** Response time of the slowest request, never negative. */
  long slowest() {
    return Math.max(0, slowestTime);
  }

  /**
   * The group as a sample, shaped like the one a JMeter Transaction Controller reports so that
   * dashboards recognise it as a transaction.
   */
  SampleResult toSampleResult(String label, GroupTiming timing) {
    SampleResult result = new SampleResult();
    result.setSampleLabel(label);
    if (timing == GroupTiming.SLOWEST_REQUEST && slowestTime >= 0) {
      long start = slowestStart > 0 ? slowestStart : firstStart;
      stamp(result, start == Long.MAX_VALUE ? System.currentTimeMillis() : start, slowest());
    } else {
      long start = firstStart == Long.MAX_VALUE ? System.currentTimeMillis() : firstStart;
      stamp(result, start, elapsed());
    }
    String message = PageLoadGroupController.TRANSACTION_MESSAGE_PREFIX + count
        + ", number of failing samples : " + failures;
    result.setResponseMessage(message);
    result.setSuccessful(failures == 0);
    if (failures == 0) {
      result.setResponseCodeOK();
    }
    result.setDataType(SampleResult.TEXT);
    result.setResponseData(message, StandardCharsets.UTF_8.name());
    result.setBytes(bytes);
    result.setSentBytes(sentBytes);
    return result;
  }

  /** Times a sample that began at {@code start}, whichever end of it JMeter is set to stamp. */
  private static void stamp(SampleResult result, long start, long time) {
    result.setStampAndTime(result.isStampedAtStart() ? start : start + time, time);
  }
}
