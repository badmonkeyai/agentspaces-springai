# Contributing to AgentSpaces Spring AI

Thank you for your interest in contributing. AgentSpaces Spring AI is an
Apache 2.0 project from Bad Monkey, Inc., and everything in this repository
stays Apache 2.0.

This repository holds the Spring AI integration only: fleet tools, crash-safe
LLM workers, model access as a fleet service, the Spring AI embedder for
semantic discovery, fleet-wide usage, and MCP export. Changes to the
coordination fabric itself (peering, spaces, capabilities, the annotation
model) belong in the [AgentSpaces core repository](https://github.com/badmonkeyai/agentspaces).

## Before you start

- **Questions and ideas** are welcome as [GitHub issues](https://github.com/badmonkeyai/agentspaces-springai/issues)
  or discussions. For anything protocol-shaped, read the AgentSpaces
  specification first (`SPEC.md` and `TECH-SPEC.md` in agentspaces-spec).
- **Security issues** must not be filed as public issues. See
  [SECURITY.md](SECURITY.md) for private reporting.
- **Code of conduct:** by participating you agree to the
  [Code of Conduct](CODE_OF_CONDUCT.md).

## Building

The build needs JDK 21 and Maven, and the AgentSpaces core libraries at the
version `agentspaces.version` names in `pom.xml`. Once they are on Maven
Central, the build needs nothing else:

```
mvn verify
```

Until then, install the core into your local repository first:

```
git clone https://github.com/badmonkeyai/agentspaces.git
mvn -f agentspaces/pom.xml install -DskipTests
mvn verify
```

The tests run against stub models and need no API key.

The example applications build only under `-Pexamples`. CI builds them, so run
`mvn verify -Pexamples` before a change that could affect them.

Publication to Maven Central sits behind `-Pcentral-publish`, which attaches
source and javadoc jars, signs, and uploads. To check the publication
artifacts locally without a signing key:

```
mvn install -Pcentral-publish -Dgpg.skip=true
```

## Developer Certificate of Origin (DCO)

Contributions require a [DCO](https://developercertificate.org/) sign-off:
every commit must carry a `Signed-off-by` line matching the commit author,
which `git commit -s` adds for you. Signing off certifies that you wrote the
change or otherwise have the right to submit it under the Apache 2.0 license.
A bot will check this on pull requests.

## Pull requests

- Keep PRs focused; separate refactoring from behavior changes.
- Every source file carries the Apache 2.0 header.
- Public classes and methods carry javadoc. The `central-publish` build runs
  javadoc's lint, so broken references fail the release.
- Tests accompany changes. Tests use stub models and the core's
  `agentspaces-test-support` rather than live providers or sleeps.
- Follow Spring's program-by-interface and dependency-injection style: one
  auto-configuration per feature, every bean overridable.

### Opening a pull request

You can open a pull request without an issue; give the context and the reason in its description. Open an issue first
when you want to discuss an approach. Do not open a pull request from an account an autonomous bot runs, or for an
issue someone else holds. For small polish changes, file an issue or write to oss@badmonkey.ai instead.

The pull request title feeds the changelog, so keep it short and put type and file names in backticks. Name a related
issue in the description ("Fixes #123"), not in the title.

Before you open one:

- add tests that exercise the code you added or changed;
- run `mvn clean verify`, and the integration tests near your change where you can;
- have a person review every change, especially code a coding agent wrote.

## Commit messages

The title is short (under 50 characters where it fits), starts with an uppercase verb, and has no prefix and no issue
or pull request number. Wrap the body at about 72 characters, put `Fixes #123`, `Closes #456` or `See #123` after it,
and end with the `Signed-off-by` trailer. Put annotations in backticks so GitHub does not mention a user by mistake.
The project follows the sign-off model of [Hello DCO, Goodbye CLA](https://spring.io/blog/2025/01/06/hello-dco-goodbye-cla-simplifying-contributions-to-spring).

A good commit message:

```text
Add Contribution Guidelines

This commit adds CONTRIBUTING.md describing the contribution
procedure and links it from the README.

Fixes #123
Closes #456

Signed-off-by: Firstname Lastname <username@users.noreply.github.com>
```

A bad one, with a prefix and the issue number in the title and no sign-off:

```text
docs: GH-123 add contribution guidelines (#456)
```

When a pull request has both an issue and a pull request number, the committer who merges it names both in the body,
as above, and keeps the number out of the title.

## Source code style

AgentSpaces Spring AI follows the source code style of Spring AI, Embabel, and
similar projects: the [Spring Framework code style](https://github.com/spring-projects/spring-framework/wiki/Code-Style)
with some exceptions, and its [IntelliJ IDEA editor settings](https://github.com/spring-projects/spring-framework/blob/main/src/idea/spring-framework.xml).
The build does not run a formatter; format to the
[spring-javaformat](https://github.com/spring-io/spring-javaformat) conventions
by hand or with its IDE plugin.

This project defines no wire format of its own. A change that needs one (a new
entry type other peers must read, say) belongs in the core repository, where
the specification, the cross-language clients, and the golden vectors move
together.

## What to work on

Issues labeled `good first issue` and `help wanted` are curated entry points.
The design memo in [`docs/design.md`](docs/design.md) records what is built and
what is still open; picking an open item and discussing the approach in an
issue first is a great way to contribute.
