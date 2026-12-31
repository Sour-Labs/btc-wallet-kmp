# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 1. Think Before Coding

**Don't assume. Don't hide confusion. Surface tradeoffs.**

Before implementing:
- State your assumptions explicitly. If uncertain, ask.
- If multiple interpretations exist, present them - don't pick silently.
- If a simpler approach exists, say so. Push back when warranted.
- If something is unclear, stop. Name what's confusing. Ask.

## 2. Simplicity First

**Minimum code that solves the problem. Nothing speculative.**

- No features beyond what was asked.
- No abstractions for single-use code.
- No "flexibility" or "configurability" that wasn't requested.
- No error handling for impossible scenarios.
- If you write 200 lines and it could be 50, rewrite it.

Ask yourself: "Would a senior engineer say this is overcomplicated?" If yes, simplify.

## 3. Surgical Changes

**Touch only what you must. Clean up only your own mess.**

When editing existing code:
- Don't "improve" adjacent code, comments, or formatting.
- Don't refactor things that aren't broken.
- Match existing style, even if you'd do it differently.
- If you notice unrelated dead code, mention it - don't delete it.

When your changes create orphans:
- Remove imports/variables/functions that YOUR changes made unused.
- Don't remove pre-existing dead code unless asked.

The test: Every changed line should trace directly to the user's request.

## 4. Goal-Driven Execution

**Define success criteria. Loop until verified.**

Transform tasks into verifiable goals:
- "Add validation" → "Write tests for invalid inputs, then make them pass"
- "Fix the bug" → "Write a test that reproduces it, then make it pass"
- "Refactor X" → "Ensure tests pass before and after"

For multi-step tasks, state a brief plan:
```
1. [Step] → verify: [check]
2. [Step] → verify: [check]
3. [Step] → verify: [check]
```

Strong success criteria let you loop independently. Weak criteria ("make it work") require constant clarification.

## Project Overview

Bitcoin Wallet KMP Library - a Kotlin Multiplatform library for managing Bitcoin wallets. Uses the 
ACINQ bitcoin-kmp library as the core Bitcoin implementation.

## Build Commands

```bash
# Build all targets
./gradlew build

# Run all tests
./gradlew allTests

# Run tests for specific platforms
./gradlew jvmTest
./gradlew testAndroidHostTest
./gradlew iosSimulatorArm64Test
./gradlew linuxX64Test

# Check/compile without running tests
./gradlew assemble

# Publish to Maven Local (for local testing)
./gradlew publishToMavenLocal
```

## Architecture

**Target Platforms:** JVM, Android (minSdk 24), iOS (x64, arm64, simulator), Linux (x64, arm64)

**Source Set Structure:**
- `commonMain` - Shared code across all platforms, uses `expect` declarations
- `commonTest` - Shared tests
- Platform-specific source sets (`androidMain`, `iosMain`, `jvmMain`, `linuxX64Main`) provide `actual` implementations

**Technologies and patterns:**
- Kotlin Multiplatform
- Flows and coroutines
- Ktor for networking

**Dependencies:**
- `fr.acinq.bitcoin:bitcoin-kmp` - Core Bitcoin functionality

**Publishing:** Configured for Maven Central via vanniktech-maven-publish plugin. Group: `io.sourlabs.btc`, artifact: `library`.

## General instructions

Never speculate about code you have not opened. If the user references a specific file, you MUST
read the file before answering. Make sure to investigate and read relevant files BEFORE answering
questions about the codebase. Never make any claims about code before investigating unless you are 
certain of the correct answer - give grounded and hallucination-free answers.

Please write a high-quality, general-purpose solution using the standard tools available. Do not 
create helper scripts or workarounds to accomplish the task more efficiently. Implement a solution 
that works correctly for all valid inputs, not just the test cases. Do not hard-code values or 
create solutions that only work for specific test inputs. Instead, implement the actual logic that 
solves the problem generally.

Focus on understanding the problem requirements and implementing the correct algorithm. Tests are 
there to verify correctness, not to define the solution. Provide a principled implementation that 
follows best practices and software design principles.

If the task is unreasonable or infeasible, or if any of the tests are incorrect, please inform me 
rather than working around them. The solution should be robust, maintainable, and extendable.
## Local Testing (Agent Workflow)
When verifying features as part of a pipeline:
1. This is a library — no UI to test in a browser/emulator
2. Run full test suite: `./gradlew allTests`
3. For platform-specific: `./gradlew jvmTest` (fastest), `./gradlew iosSimulatorArm64Test`
4. Verify it publishes cleanly: `./gradlew publishToMavenLocal`
5. If changes affect Bad Wallet Client, test integration by updating the dependency there and building

## Lessons
- To test a full sync with no network, give `SyncManager`'s internal constructor a `newHttpClient` that returns a `MockEngine` client. `SyncManagerGapConvergenceTest` has an explorer with used addresses.
- A full sync skips an address whose transaction counts did not change. Code that changes UTXOs locally must do it in `PublicKeyManager.changeCoins`: its `reread` makes the next full sync read the coins again, and it stops a running sync from storing an older read. A change that must not happen without that mark calls `markToReread` inside `withCoinsLock` instead. That read frees a locked coin, but it does not bring back a deleted coin that a `PENDING` transaction spends.
- To test `BitcoinKit` itself with no network, point `SyncConfig.CustomApi` at a JDK `HttpServer` in `jvmTest`, as `BitcoinKitSendTest` does.
- `advanceTimeBy` can return before a poll ends, because `MockEngine` answers on its own dispatcher. Hold each poll at its first request (`/blocks/tip/hash`) instead, as `onePoll` in `SyncManagerReorgTest` does.
- Each poll reads the unread addresses again, also without a new block. A test that needs `failedAddresses` to stay above 0 over a poll must keep those addresses failing.
- When you change a public signature, run `./gradlew updateLegacyAbi` and keep the new `library/api/jvm/library.api` in the same change, or CI fails at `checkLegacyAbi`. The check does not see every change that breaks users, and an added line can break them too: read "Public API Check" in `CONTRIBUTING.md`, which lists what to review by hand.
- No check compiles the Kotlin examples in `README.md`. When you change one, paste it into a temporary `jvmTest` and run it.
- On Linux, `linuxX64Test` can fail while every test passes, because Gradle fails to collect the results. Run `linkDebugTestLinuxX64`, then `library/build/bin/linuxX64/debugTest/test.kexe`, as CI does. It takes `--ktest_filter=<pattern>`.
- The change output is at a random position, so two builds of the same send can have different txids. A test must find an output by its script, and use a send without change when it needs the same transaction twice.
