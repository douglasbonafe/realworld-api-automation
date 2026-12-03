# RealWorld API Automation

> **Demo project, demo pipeline.** This repository is a portfolio demo, so its CI is a demo too. To save GitHub Actions minutes it does not run on every push or pull request: it runs on a schedule, on the 1st and 16th of each month (about every 15 days), and on demand from the Actions tab. To use it as a real gate, add `push` and `pull_request` triggers back to the workflow. GitHub pauses scheduled workflows after 60 days without repository activity; re-enable them from the Actions tab.

One API test suite for the [RealWorld](https://github.com/gothinkster/realworld) "Conduit" API (a Medium clone: users, articles, comments, favourites, follows, tags), written three times in Java:

| Module | Stack |
|---|---|
| `testng-java-httpclient` | JDK `java.net.http` + Jackson + TestNG + AssertJ |
| `springboot-junit-restclient` | Spring Boot 4 + JUnit 6 + `RestClient` + AssertJ |
| `springboot-restassured` | Spring Boot 4 + JUnit 6 + REST Assured + JSON Schema |

Each module has the same 29 tests with the same names and the same assertions, so the differences between them come from the stack. A fourth module, `conduit-reference-server`, is a small in-memory Conduit implementation that CI runs the suites against.

## Why there is a reference server

The obvious target, the public sandbox at `https://api.realworld.show/api`, is a poor CI dependency:

- It keeps **one global session**: register user A, register user B, and A's token now resolves to B. Two concurrent test runs authenticate as each other.
- It breaks the RealWorld spec in several places: anonymous reads return 404, list filters return nothing, `GET /tags` is a fixed list, duplicate usernames are accepted. On 2026-12-03 all five `contract-gaps` tests that can run against it failed for those reasons.
- It is a third-party service that can change or go down without a commit here.

So CI starts `conduit-reference-server` locally instead. To make sure the suites are not passing against a server shaped to fit them, CI first runs the **upstream RealWorld Hurl suite** (pinned to a commit of `gothinkster/realworld`) against the reference server. That suite was written by the RealWorld project, not by this repository.

The sandbox is still useful as a second opinion, so a CI job runs against it as an informational, non-blocking job. Its divergences from the spec are written up in [docs/contract-findings.md](docs/contract-findings.md).

## What the tests check

| Class | Tests | Covers |
|---|---:|---|
| `AuthenticationTest` | 9 | register, invalid registration (422 with field errors), login, wrong password and unknown account (identical 401s), `GET /user` with no token, a bad token and a valid one, partial `PUT /user` re-read with `GET /user` |
| `ArticlesTest` | 10 | create (slug derived by rule, author, counters), anonymous create (401), read, unknown slug (404), partial update (unchanged fields stay unchanged, re-read), delete then 404, favourite and unfavourite (flag and count, re-read), `limit`, `limit`+`offset` paging over articles the test created, feed requires auth |
| `CommentsAndTagsTest` | 3 | comment create, list, delete then absent; anonymous comment (401); tags catalogue shape |
| `ContractGapsTest` | 7 | spec behaviour the sandbox breaks: anonymous article and comment reads, duplicate username (409), author filter with paging, new tags in `GET /tags`, follow + feed, ownership (403, article unchanged) |

Writes are checked by reading the resource back, and partial updates assert the fields that should *not* change.

### Groups

| Group | Default run (sandbox) | `reference` profile (CI) |
|---|---|---|
| `smoke`, `contract` | run | run |
| `contract-gaps` | excluded | run, blocking |
| `multi-user` (needs two live sessions) | excluded | run, blocking |

## Running it

Requirements: JDK 25 and Maven 3.9+. Nothing else; the reference server is part of the build.

```bash
# The CI path: build the reference server, start it with seed data on port 3000,
# run all three modules with every group, stop the server.
scripts/run-against-reference.sh

# One module, or another port
scripts/run-against-reference.sh springboot-restassured
PORT=3100 scripts/run-against-reference.sh

# Against the public sandbox (smoke + contract only; sequential, see above)
mvn test

# Against any other RealWorld backend, with every group
mvn test -Preference -Drealworld.base.url=http://localhost:8000/api
```

To run the reference server on its own:

```bash
mvn -q -pl conduit-reference-server -am package -DskipTests
java -jar conduit-reference-server/target/conduit-reference-server.jar --port 3000 --seed
curl -s http://127.0.0.1:3000/api/articles | head -c 300
```

`--seed` loads three users and four articles from `conduit-reference-server/src/main/resources/seed.json`. State is in memory and gone when the process stops.

> On the TestNG module, `-Dgroups=contract-gaps` alone runs **zero** tests and reports success, because Surefire intersects it with the exclusions in `testng.xml`. Use a suite file instead: `-Dtestng.suite.file=src/test/resources/testng-contract-gaps.xml -DfailIfNoTests=true`.

## CI

`.github/workflows/ci.yml`, on the 1st and 16th of each month and on demand:

1. **conformance**: build and start the reference server, run the pinned upstream Hurl suite against it.
2. **suites**: a matrix over the three modules, each job running `scripts/run-against-reference.sh <module>` against its own fresh server. `fail-fast: false`, so one stack failing does not hide the result of the others.

A third job, **public-sandbox**, runs on every scheduled or manual run, with `continue-on-error: true`. It runs the default groups (expected to pass) and then `contract-gaps` (expected to fail until the sandbox changes).

No secrets are needed.

## Comparing the stacks

[docs/framework-comparison.md](docs/framework-comparison.md) has the detail. In short: REST Assured needs the least infrastructure (no client, no DTOs) and gives JSON Schema validation and full request/response logging on failure for one line each, at the price of untyped assertions. `RestClient` makes sense when the same client is production code. Plain `java.net.http` needs five dependencies (TestNG, two Jackson artifacts, AssertJ, an SLF4J binding) and no framework. The three modules end up within a few percent of each other in total lines.

## Limits

- The reference server implements the RealWorld API for testing, not for production: no persistence, no token expiry, one global lock, SHA-256 password hashes.
- Passing the upstream Hurl suite shows the reference server agrees with the spec on what that suite checks, not everywhere.
- Within a module, tests run sequentially so the same configuration works against the sandbox. Against the reference server they could run in parallel; they do not.
- No performance, load or security testing.

## Docs

- [docs/contract-findings.md](docs/contract-findings.md): where the public sandbox diverges from its spec, with `curl` reproductions
- [docs/api-contract.md](docs/api-contract.md): the contract as observed, endpoint by endpoint
- [docs/framework-comparison.md](docs/framework-comparison.md): the three stacks side by side
- [docs/architecture.md](docs/architecture.md): design decisions shared by the modules
