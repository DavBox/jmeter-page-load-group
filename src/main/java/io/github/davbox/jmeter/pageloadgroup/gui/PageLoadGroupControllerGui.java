/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.davbox.jmeter.pageloadgroup.gui;

import java.awt.BorderLayout;
import java.awt.event.ItemEvent;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import io.github.davbox.jmeter.pageloadgroup.GroupTiming;
import io.github.davbox.jmeter.pageloadgroup.PageLoadGroupController;
import org.apache.jmeter.control.gui.AbstractControllerGui;
import org.apache.jmeter.gui.util.VerticalPanel;
import org.apache.jmeter.testelement.TestElement;

/** GUI for {@link PageLoadGroupController}. */
public class PageLoadGroupControllerGui extends AbstractControllerGui {

  private static final long serialVersionUID = 1L;

  private final JCheckBox limitMaxParallel =
      new JCheckBox("Limit max number of parallel executions");
  private final JTextField maxParallel = new JTextField(8);
  private final JComboBox<GroupTiming> groupTiming = new JComboBox<>(GroupTiming.values());

  public PageLoadGroupControllerGui() {
    init();
  }

  @Override
  public String getStaticLabel() {
    return "Page Load Group";
  }

  @Override
  public String getLabelResource() {
    return null;
  }

  @Override
  public TestElement createTestElement() {
    PageLoadGroupController controller = new PageLoadGroupController();
    modifyTestElement(controller);
    return controller;
  }

  @Override
  public void modifyTestElement(TestElement element) {
    configureTestElement(element);
    if (element instanceof PageLoadGroupController) {
      PageLoadGroupController controller = (PageLoadGroupController) element;
      controller.setGroupTiming((GroupTiming) groupTiming.getSelectedItem());
      controller.setLimitMaxParallel(limitMaxParallel.isSelected());
      if (limitMaxParallel.isSelected()) {
        controller.setMaxConcurrentAsyncInController(parseMaxParallel(controller));
      }
    }
  }

  @Override
  public void configure(TestElement element) {
    super.configure(element);
    if (element instanceof PageLoadGroupController) {
      PageLoadGroupController controller = (PageLoadGroupController) element;
      groupTiming.setSelectedItem(controller.getGroupTiming());
      limitMaxParallel.setSelected(controller.isLimitMaxParallel());
      maxParallel.setText(String.valueOf(controller.getMaxConcurrentAsyncInController()));
      maxParallel.setEnabled(controller.isLimitMaxParallel());
    }
  }

  @Override
  public void clearGui() {
    super.clearGui();
    groupTiming.setSelectedItem(GroupTiming.FIRST_SENT_TO_LAST_RECEIVED);
    limitMaxParallel.setSelected(false);
    maxParallel.setText("");
    maxParallel.setEnabled(false);
  }

  private int parseMaxParallel(PageLoadGroupController controller) {
    try {
      return Math.max(1, Integer.parseInt(maxParallel.getText().trim()));
    } catch (NumberFormatException e) {
      return controller.getDefaultMaxConcurrentAsyncInController();
    }
  }

  private void init() {
    setLayout(new BorderLayout(0, 5));
    setBorder(makeBorder());
    add(makeTitlePanel(), BorderLayout.NORTH);

    VerticalPanel options = new VerticalPanel();
    // Two short lines: a Swing HTML label does not wrap, so one long line is cut off in a
    // narrow window.
    options.add(new JLabel("<html>Direct <b>bzm - HTTP Sampler</b> children run in parallel, "
        + "like a browser loading a page.<br>Each request is reported on its own, plus one page "
        + "sample named after this controller.</html>"));
    JPanel timingRow = new JPanel(new BorderLayout(8, 0));
    timingRow.add(new JLabel("Group time: "), BorderLayout.WEST);
    timingRow.add(groupTiming, BorderLayout.CENTER);
    options.add(timingRow);
    options.add(limitMaxParallel);
    JPanel row = new JPanel(new BorderLayout(8, 0));
    row.add(new JLabel("Max parallel: "), BorderLayout.WEST);
    row.add(maxParallel, BorderLayout.CENTER);
    options.add(row);
    maxParallel.setEnabled(false);
    limitMaxParallel.addItemListener(
        e -> maxParallel.setEnabled(e.getStateChange() == ItemEvent.SELECTED));
    add(options, BorderLayout.CENTER);
  }
}
