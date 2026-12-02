---
title: Maven and Gradle
description: Add Fornax4j to a Maven or Gradle build from Maven Central - the org.fornax4j engine modules, the natives jar for each platform, and how a GPU backend is chosen.
---

From the first release, Fornax4j is on Maven Central under the group **`org.fornax4j`**. A build needs two things: an
engine module, and the **natives jar** for your platform, which holds the engines' native libraries. Your app then
needs no native build of its own.

For a complete app to copy, see [`samples/hello-fornax`](https://github.com/liberation-data/fornax4j/tree/main/samples/hello-fornax):
a standalone Gradle and Maven project that streams a chat reply from Qwen3 4B. Fetch the model, then run
`./gradlew run` or `mvn -q compile exec:java`. To try it against a Fornax4j you built, `./gradlew publishToMavenLocal`
in the Fornax4j repository and run the sample with `-PfornaxLocal=true -PfornaxVersion=0.3.3-SNAPSHOT` (Gradle) or
`-Dfornax.version=0.3.3-SNAPSHOT` (Maven).

## The artifacts

The Java modules, each with sources and javadoc jars:

| Artifact | |
|---|---|
| `fornax-llama` | language and vision language models, embeddings and reranking (llama.cpp, with `mtmd` for images) |
| `fornax-tts` | text to speech (llama.cpp's audio generation) |
| `fornax-sd` | images and video (stable-diffusion.cpp) |
| `fornax-acestep` | ACE-Step songs (acestep.cpp) |
| `fornax-yue2` | YuE2 songs (yue2.cpp) |
| `fornax-whisper` | speech to text with word timings (whisper.cpp) |
| `fornax-demucs` | stem separation: vocals and backing, drums, bass, ... (stems.cpp) |
| `fornax-server` | an OpenAI-compatible HTTP server over the engines (JDK only) |
| `fornax-jitllm` | language and embedding models in Java on the GPU, through TornadoVM ([jitllm](/docs/guides/jitllm/)) |
| `fornax-core` | what they share; each engine module brings it in |
| `fornax-cli` | the [`fornax` command](/docs/guides/cli/), with `Main-Class` set, for `jbang org.fornax4j:fornax-cli:0.3.2`. Its POM takes the natives through `fornax-natives` (below), so Maven and JBang pick the host's jar; a Gradle build adds one itself |
| `fornax-bom` | the versions of all of these and the natives below, to import once |

The natives, one jar per platform and GPU backend, each with all seven engines' libraries:

| Natives artifact | Platform | GPU backend |
|---|---|---|
| `fornax-natives-linux-x86_64-vulkan` | Linux x86-64 (glibc 2.39 or newer: Ubuntu 24.04, Fedora 40 or newer) | Vulkan (AMD, Intel, NVIDIA) |
| `fornax-natives-macos-aarch64-metal` | macOS 13.3 or newer on Apple silicon | Metal |

`fornax-natives` is a POM that depends on the one for the building machine (Maven only).

On Linux, the GPU's Vulkan driver must be installed; it usually is. The Linux natives jar is about 130 MB.

The Java packages keep their names: `org.liberationdata.fornax`, `org.liberationdata.fornax.llama` and so on.

## Gradle

In `build.gradle.kts`, pick the natives jar for the machine that builds:

```kotlin
val fornaxNatives =
    if (System.getProperty("os.name").startsWith("Mac")) "macos-aarch64-metal" else "linux-x86_64-vulkan"

dependencies {
    implementation(platform("org.fornax4j:fornax-bom:0.3.2"))  // versions for everything below
    implementation("org.fornax4j:fornax-llama")
    runtimeOnly("org.fornax4j:fornax-natives-$fornaxNatives")
}
```

Add more engine modules (`fornax-sd`, `fornax-tts`, ...) the same way, without a version; one natives jar covers all of
them. Gradle doesn't run Maven's OS profiles, so `fornax-natives` gives a Gradle build nothing: name the jar as above.

## Maven

Import the BOM once, then add modules without versions. `fornax-natives` brings in the natives jar for the machine
that builds: Maven activates its profiles by the OS and arch, so your POM needs none.

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.fornax4j</groupId>
            <artifactId>fornax-bom</artifactId>
            <version>0.3.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>org.fornax4j</groupId>
        <artifactId>fornax-llama</artifactId>
    </dependency>
    <dependency>
        <groupId>org.fornax4j</groupId>
        <artifactId>fornax-natives</artifactId>
        <type>pom</type>
        <scope>runtime</scope>
    </dependency>
</dependencies>
```

To ship for another platform than the one building, name its natives jar instead (`fornax-natives-macos-aarch64-metal`,
version from the BOM).

## Running

Run with `--enable-native-access=ALL-UNNAMED`, as for any Fornax4j app.

The first time an engine loads, Fornax4j extracts its library from the natives jar into a per-version cache and loads it
from there:

- Linux: `~/.cache/fornax/<version>/<platform>/` (`$XDG_CACHE_HOME/fornax/...` when that is set)
- macOS: `~/Library/Caches/fornax/<version>/<platform>/`

Move the cache with `-Dfornax.cache.dir` or `FORNAX_CACHE_DIR`. Each copy is written to a temporary file and moved into
place, so several JVMs starting at once never load a half-written library, and a copy is reused for as long as it
matches the jar's. A directory Fornax4j creates is yours alone (0700), and one of yours
that others may write to has that taken away. One that belongs to someone else (other than root), that others may write
to and you can't change, or that others could replace (a directory above it is theirs, or is writable by them and not
sticky) is refused, so give each user a cache of their own, somewhere only they can write.

## Choosing a backend

Each natives jar is one platform and one GPU backend, so **the jar you add is the choice**.

- Natives jars for different platforms can sit side by side. To ship one build for every platform, add both;
  Fornax4j loads the one for the machine it runs on.
- If jars for several backends of the same platform are on the classpath, `-Dfornax.backend=vulkan` (or the
  `FORNAX_BACKEND` environment variable) picks one. Otherwise Fornax4j prefers Metal, then CUDA, HIP, Vulkan and the CPU,
  in that order.
- For HIP (ROCm), CUDA or anything else without a natives jar, build the libraries yourself
  ([Choosing a GPU backend](/docs/guides/gpu-backends/)) and point `-Dfornax.library.path` at them. An explicit path
  always wins over a natives jar.

The full search order is then:

1. `-Dfornax.<name>.lib`, an exact file;
2. `-Dfornax.library.path`;
3. `FORNAX_LIBRARY_PATH`;
4. a natives jar on the classpath.

The first three must be full paths.
