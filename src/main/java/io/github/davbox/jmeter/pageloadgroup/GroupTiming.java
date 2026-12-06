/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.davbox.jmeter.pageloadgroup;

/** How the page sample of a {@link PageLoadGroupController} is timed. */
public enum GroupTiming {

  /**
   * From the first request of the group being sent to the last response arriving: what a browser
   * measures as the load time, including the few milliseconds between requests being sent.
   */
  FIRST_SENT_TO_LAST_RECEIVED("First request sent → last response received (browser page load)"),

  /** The response time of the slowest request of the group, exactly. */
  SLOWEST_REQUEST("Slowest request");

  private final String label;

  GroupTiming(String label) {
    this.label = label;
  }

  public String label() {
    return label;
  }

  @Override
  public String toString() {
    return label; // shown in the GUI's combo box
  }

  /** Parses a stored value, falling back to the default for a missing or unknown one. */
  public static GroupTiming fromProperty(String value) {
    if (value != null) {
      for (GroupTiming timing : values()) {
        if (timing.name().equalsIgnoreCase(value.trim())) {
          return timing;
        }
      }
    }
    return FIRST_SENT_TO_LAST_RECEIVED;
  }
}
