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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * One GET of a feed. A status other than 200 or - to a conditional request - 304 is an {@link IOException} (a redirect
 * is not followed), and so is a body over the format's cap. The request names the plugin and its version and nothing
 * about the node.
 */
final class FeedFetcher {

	/**
	 * @param notModified the publisher answered 304: what the feed holds is still what it publishes
	 * @param body        the body of a 200; null with {@code notModified}
	 * @param etag        the answer's {@code ETag}, to send back next time; null when it had none
	 */
	record Fetched(boolean notModified, byte[] body, String etag, String lastModified) {
	}

	private final HttpClient client;
	private final Duration timeout;
	private final String userAgent;

	FeedFetcher(Duration timeout, String userAgent) {
		this.timeout = timeout;
		this.userAgent = userAgent;
		this.client = HttpClient.newBuilder()
				.connectTimeout(timeout)
				.followRedirects(HttpClient.Redirect.NEVER)
				.build();
	}

	/**
	 * @param etag         the {@code ETag} of the result the feed holds, or null - then the request is unconditional
	 * @param lastModified its {@code Last-Modified}, or null
	 */
	Fetched fetch(URI url, int maxBytes, String etag, String lastModified) throws IOException, InterruptedException {
		HttpRequest.Builder request = HttpRequest.newBuilder(url)
				.timeout(timeout)
				.header("Accept", "*/*")
				.header("User-Agent", userAgent)
				.GET();
		boolean conditional = null != etag || null != lastModified;
		if (null != etag)
			request.header("If-None-Match", etag);
		if (null != lastModified)
			request.header("If-Modified-Since", lastModified);
		HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
		try (InputStream in = response.body()) {
			int status = response.statusCode();
			if (304 == status && conditional)
				return new Fetched(true, null, etag, lastModified);
			if (200 != status)
				throw new IOException("HTTP " + status + ((status / 100 == 3) ? " - a redirect is not followed" : ""));
			byte[] body = in.readNBytes(maxBytes + 1);
			if (body.length > maxBytes)
				throw new IOException("the answer is over " + maxBytes + " bytes");
			return new Fetched(false, body, header(response, "ETag"), header(response, "Last-Modified"));
		}
	}

	/** A validator to send back as it came - unless it is not one plain line of a sane length. */
	private static String header(HttpResponse<?> response, String name) {
		String value = response.headers().firstValue(name).orElse(null);
		if (null == value || value.isBlank() || value.length() > 256)
			return null;
		for (int i = 0; i < value.length(); i++)
			if (value.charAt(i) < 0x20 || value.charAt(i) > 0x7e)
				return null;
		return value.strip();
	}

	void close() {
		client.shutdownNow();
	}
}
