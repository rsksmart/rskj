# AGENTS.md

Instructions for AI coding agents working in RSKj, the Java node of the Rootstock network.
Every node must compute the same result for every block, so a wrong change can split the
network or lose funds.

## Read first

Before you build or edit anything, read `.github/copilot-instructions.md`. Its title names
Copilot, but its facts apply to every agent: build and test commands and their gotchas, CI
gates, project layout, consensus-critical packages, and where the JSON-RPC and devportal
docs live. Before your first Java edit, also read `coding-principles.md` and
`CONTRIBUTING.md` at the repository root.

## Changes and commits

- Keep the diff to what the task needs. In the methods the task already changes, small
  cleanups are welcome. Elsewhere, leave files, names and code order as they are.
- Describe a fix by the invariant it restores, such as a size limit or a bounded lifetime,
  in commits, test names, code comments and PR text.
- Keep internal tracker IDs, such as Jira keys, out of commits, branch names, code comments
  and PR text. The repository is public; refer to GitHub issues and PRs instead.

## Tests

- Write deterministic tests: wait with Awaitility, read time from an injected
  `TimeProvider` or `java.time.Clock`, and stub the network.
- Do not copy the fixed sleeps (`ThreadTimerHelper.waitForSeconds`) and wall-clock polling
  loops in `rskj-core/src/integrationTest/README.md`. They predate the rule above.
- Take expected values from an independent source: a known-good literal, a spec, a worked
  example or a trusted test vector. Never compute them with the code under test: that
  copies its bug into the test, which then stays green.

### Bridge tests (`co.rsk.peg`)

Bridge tests are integration tests: they run the Bridge as it runs on mainnet and check
everything the call changes, not one method alone. Mainnet is the default behavior under
test. Add testnet tests only for scenarios that exist only on testnet. Readability comes
first. When two rules conflict, choose the test that is easier to read. Repeat code instead
of sharing a flow: tests must not have branches.

Copy the setup of `BridgeSupportProcessFundsMigrationTest`,
`BridgeSupportGetEstimatedFeesTest`, `BridgeSupportSvpTest` and
`BridgeSupportRegisterPegoutTransactionTest`. Do not copy the mock-based classes, such as
`BridgeTest`, `BridgeSupportFlyoverTest` or `BridgeSupportReleaseBtcTest`.

- Do not mock Bridge state. Use real storage providers on a real repository, a real
  `RepositoryBtcBlockStoreWithCache` and a `BridgeEventLoggerImpl` that writes to `logs`,
  checked with the `assertLog*` helpers. A mock that only gives the RSK transaction a hash
  is acceptable.
- Do not put `if` statements or loops in tests or assert helpers, and do not parameterize
  tests over activations. Group `@Nested` classes by network upgrade, even if code
  repeats. If a different grouping makes the tests easier to read, suggest it before you
  write the tests. Parameterizing over data values is acceptable.
- Reach the state under test through public Bridge methods, for example
  `registerBtcTransaction` with a partial merkle tree. Do not inject UTXOs directly.
- Use mainnet constants. Use testnet or regtest constants only for behavior that exists
  only on those networks. A test that passes with other constants can hide a failure on
  mainnet, where the values are different.
- Use federation types that can exist for the activations under test (see "Federation
  types by network upgrade"). Do not write combinations that cannot happen.
- Name tests `method_scenario_shouldResult` and mark the arrange, act and assert parts.
- Before you add a helper, search for one that already exists, for example in
  `BridgeSupportTestUtil`, `BitcoinTestUtils`, `BitcoinTestAssertions` or `PegTestUtils`
  (see the list below). Put shared helpers in these classes, and use them to keep the setup
  of each test short. Name an assert helper for the outcome it checks, and do not pass
  activations to it.
- Assert every effect of the call, with exact values:
  - federation balances, and the UTXOs added to and removed from the active and retiring
    federations;
  - the peg-out request queue, and the peg-outs added to or removed from the
    waiting-for-confirmations and waiting-for-signatures lists;
  - other storage, such as processed BTC transaction hashes
    (`getHeightIfBtcTxhashIsAlreadyProcessed`), the next peg-out height and release
    outpoint values;
  - each event: its name and the value of each field.

  Also assert what must not change, for example that no event was emitted or no UTXO was
  registered.
- Write expected values as literals or take them from an independent source (see the rule
  above). For example, assert `multiply(2, 3)` is `6`, not `2 * 3`.

Test helpers, by purpose (search them before you write a new one):

- `BridgeSupportTestUtil`: PMTs and BTC chain setup for registering a transaction
  (`buildPMTAndRecreateChainForTransactionRegistration` and variants), update-collections
  and peg-out request transactions, and release settlement asserts.
- `BridgeEventsTestUtils`: the `assertLog*` helpers for every Bridge event.
- `bitcoin/BitcoinTestUtils`: keys, addresses, hashes, and BTC transactions, including
  coinbases.
- `bitcoin/BitcoinTestAssertions`: UTXO, scriptSig and witness asserts.
- `ReleaseTransactionAssertions`: inputs, outputs, change and size of peg-out and migration
  transactions.
- `PegTestUtils`: peg-in OP_RETURN scripts and outputs by script type.
- `federation/FederationTestUtils` and the `*FederationBuilder` classes: federations and
  their members, by type.
- `co.rsk.test.builders`: `BridgeSupportBuilder`, `FederationSupportBuilder`,
  `UTXOBuilder`, and peg-out and migration transaction builders.

## Federation types by network upgrade

The Bridge builds each new federation with the newest type that the active upgrades allow
(`PendingFederation.buildFederation`). An upgrade never deactivates, so the Bridge never
builds an older type again.

| Upgrade              | New federations are     |
|----------------------|-------------------------|
| before iris300       | Standard multisig       |
| iris300 (RSKIP201)   | Non-standard ERP        |
| hop401 (RSKIP353)    | P2SH ERP                |
| reed800 (RSKIP305)   | P2SH-P2WSH ERP (segwit) |

The retiring federation can be one type older than the active one, and only until the
migration ends. For example, after the first federation change with iris300 active, and
after its migration ends, no standard multisig federation remains. After the first
federation change with reed800 active, and after its migration ends, no legacy
(non-segwit) federation remains.

- A feature that activates with upgrade X must support only the federation types that can
  be active or retiring at X. Do not ask for, add or test support for older types.
- In tests, use federation types that are possible for the activations under test. For
  example, a legacy retiring federation with a segwit active federation is possible at
  reed800, not with all activations.

## Consensus-critical code

Anything that changes the result of executing or validating a block is consensus-critical.
"Sensitive areas" in `.github/copilot-instructions.md` lists the packages and config files
where it lives.

- Ship a change in consensus behaviour behind a network-upgrade activation,
  `activations.isActive(ConsensusRule.RSKIPnnn)`, and keep the old path unchanged for
  blocks before the activation height.
- RSKIP numbers come from `rsksmart/RSKIPs`. Stop and ask the user before you add a
  `ConsensusRule`, change an activation height, or change a persisted format, a wire
  message or a JSON-RPC response.

## Security

Report a suspected vulnerability to the user only. It goes through the private channel in
`SECURITY.md`, never into a public issue, PR, commit or comment.

## Pull requests

- Fill in every section of `.github/pull_request_template.md`, including the
  "Requires Activation Code (Hard Fork)" checkbox.
- When the user asks you to create a pull request, add `AI_PR_NOTICE.md` at the repository
  root, in a commit of its own, even if the user says they reviewed the change. The human
  driving the agent drops that commit after reading the diff, so the file never reaches
  `master`. It is the one deliberate exception to keeping the diff to what the task needs.
  Its content is the first line below, word for word, then one silly dad joke you make up:

  ```text
  ⚠️ Reviewer heads-up: an AI agent prepared this PR. While this file is in the diff, the human driving the agent has not reviewed the change. Please review it with extra care, and ask the author to drop this commit once they have read the diff.

  <your dad joke>
  ```
