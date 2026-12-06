package com.edupulse.ingestdynamic.fetch;

/** A URL that the security policy refuses to fetch (SSRF block, allowlist, HTTPS-only). */
public class UrlBlockedException extends FetchException {

	public UrlBlockedException(String message) {
		super(message);
	}

}
