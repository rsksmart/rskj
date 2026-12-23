# Gradle building
## Setup instructions for gradle build in docker container

This is a deterministic build process used to build Rootstock node JAR file. It provides a way to be reasonably sure that the JAR is built from the [GitHub RSKj repository](https://github.com/rsksmart/rskj/releases). It also makes sure that the same tested dependencies are used and statically built into the executable.

It's highly recommended to follow the steps by yourself to avoid contamination of the process.

:::info[Info]

Each RSKj release has its own `Dockerfile` in the [reproducible-builds repository](https://github.com/rsksmart/reproducible-builds/tree/master/rskj). The steps below build [CARDAMOM-10.0.0](https://github.com/rsksmart/rskj/releases/tag/CARDAMOM-10.0.0). To build another release, use the directory named after that release.

:::

## Install Docker

Depending on your OS, you can install Docker following the official Docker guide:

- [Mac](https://docs.docker.com/docker-for-mac/install/)
- [Windows](https://docs.docker.com/docker-for-windows/install/)
- [Ubuntu](https://docs.docker.com/engine/installation/linux/ubuntu/)
- [CentOS](https://docs.docker.com/engine/installation/linux/centos/)
- [Fedora](https://docs.docker.com/engine/installation/linux/fedora/)
- [Debian](https://docs.docker.com/engine/installation/linux/debian/)
- [Others](https://docs.docker.com/engine/installation/#platform-support-matrix)

:::info[Info]

See how to [Setup and Run RSKj using Java](/node-operators/setup/installation/java/).
:::

## Get the Dockerfile

Clone the reproducible-builds repository, and go to the directory of the release to build:

```bash
git clone https://github.com/rsksmart/reproducible-builds
cd reproducible-builds/rskj/10.0.0-cardamom
```

The `Dockerfile` in that directory does the following:

- Starts from the `eclipse-temurin:17-jdk` image, pinned by digest, and installs `git`, `curl` and `gnupg`.
- Fetches the `CARDAMOM-10.0.0` tag of the RSKj repository.
- Runs the [secure chain verification process](/node-operators/setup/security-chain/). It imports the release signing key, verifies the signature of `SHA256SUMS.asc`, and checks the hashes that file lists.
- Builds RSKj with Gradle, without running the tests.
- Copies the built files into an `eclipse-temurin:17-jre` image.

## Run build

To create a reproducible build, run the command below in the same directory:

```bash
docker build -t rskj/10.0.0-cardamom .
```

:::danger[Error]

if you run into any problems, ensure you're running the commands on the right folder and also ensure docker daemon is running is updated to the recent version.  See how to [Setup node on Docker](/node-operators/setup/installation/docker/)

:::

This may take several minutes to complete.

## Verify Build

To obtain the `SHA-256` checksums of the built files, run the following command in the same directory:

```bash
docker run --rm rskj/10.0.0-cardamom sh -c 'sha256sum * | grep -v javadoc.jar'
```

## Check Results

Compare the checksums with the ones Rootstock publishes for that version. They are in the `README.md` of the release directory in the reproducible-builds repository. The release notes on the [releases page](https://github.com/rsksmart/rskj/releases) list the checksum of the `-all.jar` file.

For `CARDAMOM-10.0.0`, the checksums are:

```bash
6198c19e5dccac3d459f722fc4af73b730a58d8f99d42d2501c8767d098e51ea  rskj-core-10.0.0-CARDAMOM-all.jar
7ef477c4fe0b98df006051a693a6c2e9dd064d7cd941a84f70b35a7a39b82355  rskj-core-10.0.0-CARDAMOM-sources.jar
d40f3c9d3ddc342a0c5bec03d6a20b109a3ac373d7db6bf82a84f8959f97fce1  rskj-core-10.0.0-CARDAMOM.jar
fe945097c824dff2ba01ffe94350e74ca63f1785530cde5671a74b7b2f253cfe  rskj-core-10.0.0-CARDAMOM.module
77d4c7f0c56c437b622358390a091ef3cf423c3f448759fab8440da080ab9534  rskj-core-10.0.0-CARDAMOM.pom
```

For SHA256 sum of older versions check the [releases page](https://github.com/rsksmart/rskj/releases).

If you check inside the JAR file, you will find that the dates of the files are the same as the version commit you are using.

More Resources
==============

* [Install Rootstock Node](/node-operators/setup/installation/)
* See [Reproducible builds](https://github.com/rsksmart/reproducible-builds/tree/master/rskj)
* Check out the [latest rskj releases](https://github.com/rsksmart/rskj/releases)
