/*
 * Copyright 2018 Eternita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.frontcache.examples.reputationfeeder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.frontcache.plugin.PluginContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code PluginContext.reportHealth(String)} - how a plugin tells the node it is running but not doing its job, which
 * the node shows as the state {@code degraded} (the console's Plugins screen, {@code frontcache_plugin_state},
 * a {@code plugin.state} event an alert rule can hear). A node has it as of 2.16.0.
 *
 * <p><b>Reached by name, not called</b>: this plugin runs on every node from 2.13.0, and a call compiled in would be a
 * {@code NoSuchMethodError} on one without the method. The method is looked up on the API's interface - never on the
 * context's own class, which a node keeps to itself - and a node without it is told nothing: the log, the plugin's
 * status and its meters say what they always said.
 */
class NodeHealth {

	private static final Logger LOG = LoggerFactory.getLogger(NodeHealth.class);

	private final Method reportHealth;
	private boolean failed;

	NodeHealth() {
		this(PluginContext.class);
	}

	/** @param api the interface the node hands a plugin - the tests name one of their own */
	NodeHealth(Class<?> api) {
		Method found;
		try {
			found = api.getMethod("reportHealth", String.class);
		} catch (NoSuchMethodException | SecurityException e) {
			found = null;
		}
		this.reportHealth = found;
	}

	/** Whether this node takes a plugin's report. */
	boolean offered() {
		return null != reportHealth;
	}

	/**
	 * Tells the node; never throws - a report that cannot be made must not stop a fetch or a sweep.
	 *
	 * @param reason what is wrong, one line; null when nothing is any more
	 * @return whether the node was told
	 */
	synchronized boolean report(Object context, String reason) {
		if (null == reportHealth || null == context)
			return false;
		try {
			reportHealth.invoke(context, reason);
			return true;
		} catch (InvocationTargetException | IllegalAccessException | RuntimeException e) {
			Throwable cause = (e instanceof InvocationTargetException && null != e.getCause()) ? e.getCause() : e;
			if (!failed)
				LOG.warn("reputation-feeder: the node did not take a health report - an expired feed is in this log, the"
						+ " plugin's status and its meters only: {}", String.valueOf(cause));
			failed = true;
			return false;
		}
	}
}
