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
import java.util.List;

import org.frontcache.io.ActionResponse;

/**
 * {@code reputation-feeder-status} (and {@code reputation-feeder-refresh}): one entry per feed and one per list.
 * Written as JSON by the node. Times are ISO-8601 instants; it holds nothing about a visitor - the plugin sees none.
 */
public class FeederStatusResponse extends ActionResponse {

	/**
	 * One feed.
	 *
	 * @param entries             the address blocks its last good result holds, after the filters; -1 with none
	 * @param token               the publisher's own version of that result (a sync token, a timestamp)
	 * @param lastChanged         when a fetch last brought other blocks than the feed held
	 * @param validUntil          when the result stops being enforced unless the publisher confirms it again
	 * @param expired             the result is past that: its blocks are off the list
	 * @param notBefore           a refresh asked for now is refused until then - the publisher's limit
	 * @param nextRunSeconds      seconds to the next scheduled fetch; -1 when none is scheduled
	 * @param fetched             fetches that brought a result
	 * @param unchanged           fetches the publisher answered "not modified"
	 * @param refused             results fetched and not taken - not that format, out of bounds, space no list names
	 * @param failed              fetches that got no result - no connection, a timeout, another status
	 */
	public record FeedStatus(String name, String source, String url, String format, String list, String every,
			String maxAge, String lastAttempt, String lastSuccess, String lastChanged, int entries, String token,
			String validUntil, boolean expired, String lastError, int consecutiveFailures, String notBefore,
			long nextRunSeconds, long fetched, long unchanged, long refused, long failed) {
	}

	/**
	 * One list.
	 *
	 * @param blocks          the address blocks the file holds; -1 before it was written
	 * @param covered         blocks left out because another block of the list holds them
	 * @param protectedBlocks blocks a {@code never} block was cut out of - whole, or leaving the rest of the block
	 * @param writeError      why the last write kept the file as it was; null after a write
	 */
	public record ListStatus(String name, String file, List<String> feeds, int blocks, int covered, int protectedBlocks,
			String writeError) {
	}

	private final List<FeedStatus> feeds = new ArrayList<>();
	private final List<ListStatus> lists = new ArrayList<>();
	private final List<String> notes = new ArrayList<>();
	private String health;
	private boolean healthReported;

	/**
	 * What stops the plugin doing its job - the feeds that are expired; null with none. It is the reason a node shows
	 * beside the plugin's state {@code degraded} when {@link #isHealthReported()}.
	 */
	public String getHealth() {
		return health;
	}

	public void setHealth(String health) {
		this.health = health;
	}

	/**
	 * Whether this node takes the plugin's report ({@code PluginContext.reportHealth}, 2.16.0). False: an expired feed
	 * does not make the plugin {@code degraded} - alert on {@code frontcache_reputation_feed_expired} instead.
	 */
	public boolean isHealthReported() {
		return healthReported;
	}

	public void setHealthReported(boolean healthReported) {
		this.healthReported = healthReported;
	}

	public List<FeedStatus> getFeeds() {
		return feeds;
	}

	public List<ListStatus> getLists() {
		return lists;
	}

	/** What a refresh did not do, and why - a feed asked for again too soon. */
	public List<String> getNotes() {
		return notes;
	}

	/** The feed of that name, or null - for the tests. */
	FeedStatus feed(String name) {
		for (FeedStatus feed : feeds)
			if (feed.name().equals(name))
				return feed;
		return null;
	}

	ListStatus list(String name) {
		for (ListStatus list : lists)
			if (list.name().equals(name))
				return list;
		return null;
	}
}
