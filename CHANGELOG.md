# Change Log
All notable changes to this project will be documented in this file. This change log follows the conventions of [keepachangelog.com](http://keepachangelog.com/).

## [1.2.1] - 2026-12-16

### Fixed
- Empty `application/transit+msgpack` responses decode to nil with transit-clj 1.2.x instead of throwing.

### Changed
- Update test-only dependencies for Jetty 12 and Ring 1.15's Jakarta servlet bridge.

## [1.2.0] - 2026-12-09

### Added
- `:protocol` option for `:ssl-context` maps, passed to `SSLContext/getInstance` (gnarroway/hato#66). Strict version pinning is documented via `:ssl-parameters`.
- Opt-in `:retry-handler` request option, a `(fn [ex attempt req])` or `:auto`, for sync and async requests (gnarroway/hato#21).
- JSON encoding and decoding fall back to jsonista, then clojure.data.json, when cheshire is not on the classpath (gnarroway/hato#52).

### Docs
- Document that hato does not parse XML: `:as :xml`, like any unknown `:as` value, returns the body as a string (gnarroway/hato#75).
- Document timeouts and recommended production values (gnarroway/hato#18).

## [1.1.0] - 2026-12-09

### Added
- `:safe-exceptions?` request option to redact credentials from the request in thrown `ex-info` (gnarroway/hato#81).
- `:http-3` version option, available on JDK 26 and later; older JDKs get a clear `ex-info`.

### Fixed
- Cancelling the future returned by an async request now cancels the underlying request and always calls `raise` (gnarroway/hato#77).
- A user supplied `multipart/*` `Content-Type` header now keeps hato's multipart boundary (gnarroway/hato#79).
- Malformed response `Content-Type` parameters no longer throw during body coercion (gnarroway/hato#42).
- An empty query string is preserved by hato; the JDK `HttpClient` drops it from the request line, which is now documented (gnarroway/hato#80).
- Multipart requests whose parts all have a known size already carry a `Content-Length`; tests now pin this and the chunked fallback (gnarroway/hato#55).

### Changed
- Make client tests hermetic with local HTTP, HTTPS, and HTTP/2 fixtures.
- Make deps.edn the source of truth for builds and publishing.
- Replace the CI workflow with a Clojure and JDK test matrix.
- Document the maintained fork coordinates and correct `:throw-exceptions`.

## [1.0.0]

### Changed
- updated various dev dependencies
- run tests with deps instead of lein
- Propagate multipart exceptions and accept custom charsets - thanks @vincentjames501
- Allow a header's value to be a seq of src to match clj-http and multi-valued header responses - thanks @vincentjames501

## [0.9.0]
### Added
- deps.edn support - thanks @chrisbetz (#48)
- support custom data readers when coercing Clojure body - thanks @Andre0991 (#45)

### Fixed
- don't swallow exceptions in parsing transit+json - thanks @tggreene (#47)

### Changed
- replace CircleCI with github actions

## [0.8.2]
### Fixed
- Handle missing content-type header in response - thanks @oliyh (#33)

### Added
- Expose executor configuration - thanks @furiel (#31)

## [0.8.1]
### Fixed
- Automatic body decompressions should work with mixed casing content-encoding - thanks @vincentjames501 (#28)

## [0.8.0]
### Added
- Option to pass in custom middleware via request map so built in convenience wrappers can use it - thanks @csgero (#24)

### Fixed
- transit does not decode in JDK11 because `.available` is always 0 (#25)

## [0.7.2]
### Fixed
- Remove reflective calls (#22) - thanks @jimpil

## [0.7.1]
### Fixed 
- Make `request` more permissive to handle request with async? but without callbacks throwing ClassCastException (#19)

## [0.7.0]
### Changed
- Make ssl-context more permissive (#17)

### Fixed
- Exceptions are not thrown correctly in async requests with default callbacks (#13)

## [0.6.0]
### Added
- More flexibility in multipart file types (#13 thanks @vincentjames501)
- Alpha support for converting response body based on content-type with `:as :auto`

### Changed
- Use cheshire `parse-stream-strict` to decode InputStream directly. (Requires cheshire 5.9.0 or later)
- Always parse JSON non-lazily to prevent stream being closed prematurely. 
See [clj-http#489](https://github.com/dakrone/clj-http/issues/489) for similar discussion.
- Simplify code by always using InputStream BodyHandler in `client.clj`, so coercion handling is pure middleware.

### Fixed
- Content type params not being parsed

## [0.5.0]
### Added
- Websocket support (thanks @vincentjames501)

## [0.4.1] - 2011-11-19
### Fixed
- Remove reflection warnings

## [0.4.0] - 2019-08-06
### Added
- Multipart support (#1)

### Changed
- Readme notes it is now a stable API and ready for use.

## [0.3.1] - 2019-07-01
### Added
- This CHANGELOG file

### Fixed
- Double encoding of query string (#3). 

## [0.3.0] - 2019-07-01
### Added
- Support custom middleware (#2). This makes it easier for 
users to make their own request function from some stack of middleware.

## 0.2.0 - 2019-06-24
### Added
- Initial release

[Unreleased]: https://github.com/gnarroway/hato/compare/v1.0.0...HEAD
[1.0.0]: https://github.com/gnarroway/hato/compare/v0.9.0...v1.0.0
[0.9.0]: https://github.com/gnarroway/hato/compare/v0.8.2...v0.9.0
[0.8.2]: https://github.com/gnarroway/hato/compare/v0.8.1...v0.8.2
[0.8.1]: https://github.com/gnarroway/hato/compare/v0.8.0...v0.8.1
[0.8.0]: https://github.com/gnarroway/hato/compare/v0.7.2...v0.8.0
[0.7.2]: https://github.com/gnarroway/hato/compare/v0.7.1...v0.7.2
[0.7.1]: https://github.com/gnarroway/hato/compare/v0.7.0...v0.7.1
[0.7.0]: https://github.com/gnarroway/hato/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/gnarroway/hato/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/gnarroway/hato/compare/v0.4.1...v0.5.0
[0.4.1]: https://github.com/gnarroway/hato/compare/v0.4.0...v0.4.1
[0.4.0]: https://github.com/gnarroway/hato/compare/v0.3.1...v0.4.0
[0.3.1]: https://github.com/gnarroway/hato/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/gnarroway/hato/compare/v0.2.0...v0.3.0
