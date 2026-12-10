# Contributing to hato

Send bug reports, fixes, and focused feature contributions for `hato`.

## Before you start

- For work beyond a trivial fix, **open an issue first**. This lets us agree on
  the approach before you invest time.
- Check existing issues and pull requests to avoid duplicate work.

## Project layout

`hato` is a `deps.edn` library that wraps `java.net.http.HttpClient`. Source is
under `src/hato/`:

| Namespace | Purpose |
|---|---|
| `hato.client` | HTTP request execution and client construction |
| `hato.middleware` | Request and response middleware |
| `hato.conversion` | Optional body coercion support |
| `hato.multipart` | Multipart request construction |
| `hato.websocket` | WebSocket client support |

Code must stay reflection-free (`*warn-on-reflection*` is on).

## Building and testing

Requires JDK 17+.

```bash
clojure -M:test            # full suite (Kaocha)
clojure -M:1.11:test       # Clojure 1.11 matrix cell
clojure -T:build jar       # build a jar
```

The full suite is deterministic and self-contained. It makes no network calls.

Requirements for a mergeable change:

- **Tests first.** Add or update tests for the behavior you change; for a bug
  fix, include a regression test that fails before your fix and passes after.
- **Green build.** `clojure -M:test` passes and `src` compiles with **zero**
  reflection warnings (`*warn-on-reflection*` is on).
- **One scope.** Keep each pull request to one logical change.

## Commits and pull requests

- Follow [Conventional Commits](https://www.conventionalcommits.org/)
  (`feat:`, `fix:`, `docs:`, `refactor:`, `test:`, `chore:` …).
- Keep the subject in the imperative mood and under ~72 characters.
- Update `CHANGELOG.md` when your change is user-visible.
- Rebase on the latest `main` before opening the pull request.

## License

By contributing, you agree that your contributions will be licensed under the
MIT License, the same license as this project (see `LICENSE`).
