# PoC: pegouts to different bitcoin address types

Functional proof of concept for [RSKIP690](https://github.com/rsksmart/RSKIPs/blob/master/IPs/RSKIP690.md).
It is a reference for the implementation and must not be merged.

## Commits that work together

Every repository has a branch named `poc/pegout-to-different-bitcoin-address-types`.

| Project | Commit | Based on |
| --- | --- | --- |
| bitcoinj-thin | `50dcfe30d8329d27482e4bd203580f1c0cca7aa4` | `ba9bfb51b4d08abccc4c62d37d379460902aaddd` |
| rskj | The commit that adds this file | `c5af36cb701822a44e9a4e992109e79a73ae5c38` |
| powpeg-node | `35aa07ac296f5dce15e01cbf0ae315e56ac12bce` | `484e27d21be0f77020e80a4d1807fee97382ad8f` |
| rootstock-integration-tests | `500b1afae0a829c4310c7cd2456a1bbf5d6d66f5` | `eafef083b23f8e0440c821dab7f99bdf7bc7cbd7` |

## What was tested with this set

On regtest, on 2026-09-22: one pegout of each type (legacy, p2sh-segwit, bech32 and bech32m) was requested,
queued and batched into a single bitcoin transaction with the expected addresses and output scripts.

The code was committed after that run. Later changes in rskj include renaming `PegoutDestinationType` to
`PegoutAddressType` and the rejection reason to `UNSUPPORTED_ADDRESS_TYPE`.

An earlier iteration, on 2026-09-03 and 2026-09-04, used a previous version of the bitcoinj-thin changes. That is
where spending each output, pegging back in, signing with a tcpsigner, migrating the queue across the activation and
replaying from genesis were validated, with Bitcoin Core 31.1.0. That exact code is not in these branches, so those
results should be repeated with the final implementation.

## Known limitations

- The rule is called `RSKIP560` here, a provisional number. The final one is `RSKIP690`.
- It activates at block 600 on regtest, to cover both sides of the fork in the same chain.
- The rskj production code compiles with this set, but its tests were not adapted to `LegacyAddress` and do not
  compile.
- The integration test calls `releaseBtcToSegwit()`, from the first iteration, and needs to be updated.
- The order of the rejections does not fully follow RSKIP690.

## How to build it

1. In bitcoinj-thin, with JDK 8: `mvn clean install -DskipTests`. It installs `0.14.4-rsk-19-SNAPSHOT` in `~/.m2`.
2. Clone rskj and powpeg-node next to each other. In powpeg-node, include the local rskj build with
   `DONT-COMMIT-settings.gradle`.
3. In powpeg-node, with JDK 17: `./gradlew clean build -x test --dependency-verification=lenient`.
