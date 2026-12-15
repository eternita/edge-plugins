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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The plugin's series on one exporter's registry (which prefixes the names {@code frontcache.}): per feed
 * {@code reputation.feed.entries}, {@code .age.seconds}, {@code .expired} and {@code .fetches{outcome}}, per list
 * {@code reputation.list.blocks} and {@code .protected}. Every value is read at scrape time; the labels are the
 * config's feed and list names, so they are bounded by it, and follow a reload.
 *
 * <p>The only class here that names Micrometer - the plugin reaches it through {@link #sync}, so the plugin itself
 * loads where Micrometer is not on the class path.
 */
final class FeederMeters {

	private static final String[] OUTCOMES = { "ok", "unchanged", "refused", "failed" };

	private final MeterRegistry registry;
	private final Map<String, List<Meter>> feeds = new HashMap<>();
	private final Map<String, List<Meter>> lists = new HashMap<>();

	private FeederMeters(MeterRegistry registry) {
		this.registry = registry;
	}

	/**
	 * Brings one registry's series in line with the config.
	 *
	 * @param bound what the last call for this registry returned, or null
	 * @return the handle to pass next time
	 */
	static Object sync(Object bound, Object registry, ReputationFeederPlugin plugin, Collection<String> feedNames,
			Collection<String> listNames) {
		FeederMeters meters = (bound instanceof FeederMeters m) ? m : new FeederMeters((MeterRegistry) registry);
		meters.apply(plugin, feedNames, listNames);
		return meters;
	}

	private void apply(ReputationFeederPlugin plugin, Collection<String> feedNames, Collection<String> listNames) {
		drop(feeds, feedNames);
		drop(lists, listNames);
		for (String feed : feedNames)
			feeds.computeIfAbsent(feed, name -> {
				List<Meter> meters = new ArrayList<>();
				meters.add(Gauge.builder("reputation.feed.entries", plugin, p -> p.feedEntries(name)).tag("feed", name)
						.description("Address blocks the feed's last good result holds").register(registry));
				meters.add(Gauge.builder("reputation.feed.age.seconds", plugin, p -> p.feedAgeSeconds(name)).tag("feed", name)
						.description("Seconds since the publisher last gave or confirmed that result").register(registry));
				meters.add(Gauge.builder("reputation.feed.expired", plugin, p -> p.feedExpired(name)).tag("feed", name)
						.description("1 while the result is older than max-age and its blocks are off the list")
						.register(registry));
				for (String outcome : OUTCOMES)
					meters.add(FunctionCounter.builder("reputation.feed.fetches", plugin, p -> p.feedFetches(name, outcome))
							.tag("feed", name).tag("outcome", outcome)
							.description("Fetches: ok (a result taken), unchanged (confirmed), refused (not taken), failed")
							.register(registry));
				return meters;
			});
		for (String list : listNames)
			lists.computeIfAbsent(list, name -> {
				List<Meter> meters = new ArrayList<>();
				meters.add(Gauge.builder("reputation.list.blocks", plugin, p -> p.listBlocks(name)).tag("list", name)
						.description("Address blocks conf/lists/<list>.txt holds").register(registry));
				meters.add(Gauge.builder("reputation.list.protected", plugin, p -> p.listProtected(name)).tag("list", name)
						.description("Blocks a never block was cut out of").register(registry));
				return meters;
			});
	}

	private void drop(Map<String, List<Meter>> bound, Collection<String> names) {
		bound.entrySet().removeIf(entry -> {
			if (names.contains(entry.getKey()))
				return false;
			for (Meter meter : entry.getValue())
				registry.remove(meter);
			return true;
		});
	}
}
