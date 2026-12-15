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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * {@link NodeHealth} against stand-ins for the two kinds of node: one whose API has {@code reportHealth(String)} and
 * one whose API does not - whatever the API this build compiles against happens to have.
 */
public class NodeHealthTest {

	/** A 2.16.0 node's API, as far as this goes. */
	public interface WithHealth {
		void reportHealth(String reason);
	}

	/** An older node's. */
	public interface WithoutHealth {
		String nodeId();
	}

	/** As a node's context is: a class the plugin cannot name, behind the public interface. */
	private static final class Context implements WithHealth, WithoutHealth {
		final List<String> reasons = new ArrayList<>();
		boolean refuses;

		@Override
		public void reportHealth(String reason) {
			if (refuses)
				throw new IllegalStateException("not today");
			reasons.add(reason);
		}

		@Override
		public String nodeId() {
			return "fc-test-1";
		}
	}

	@Test
	public void aNodeWithTheMethodIsToldThroughTheInterface() {
		NodeHealth health = new NodeHealth(WithHealth.class);
		Context context = new Context();
		assertTrue(health.offered());
		assertTrue(health.report(context, "1 feed is expired"));
		assertTrue(health.report(context, null));
		assertEquals(java.util.Arrays.asList("1 feed is expired", null), context.reasons);
	}

	@Test
	public void aNodeWithoutTheMethodIsToldNothingAndNothingThrows() {
		NodeHealth health = new NodeHealth(WithoutHealth.class);
		Context context = new Context();
		assertFalse(health.offered());
		assertFalse(health.report(context, "1 feed is expired"));
		assertEquals(Collections.emptyList(), context.reasons);
	}

	@Test
	public void aNodeThatThrowsOrAContextThatIsNotOneNeverStopsThePlugin() {
		NodeHealth health = new NodeHealth(WithHealth.class);
		Context context = new Context();
		context.refuses = true;
		assertFalse(health.report(context, "1 feed is expired"));
		assertFalse(health.report(context, "said again"));
		assertFalse("not the API's", health.report("a string", "1 feed is expired"));
		assertFalse(health.report(null, "1 feed is expired"));
	}
}
