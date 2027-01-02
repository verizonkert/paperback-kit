# paperback-kit Maven Repository (`mvn-repo`)

This branch hosts the published Maven artifacts for **`com.github.verizonkert:paperback-kit`** so Android and Kotlin/JVM projects can resolve it directly via Gradle or Apache Maven without Maven Central, JitPack, or a GitHub Packages token.

Artifacts are automatically published here by [`.github/workflows/publish.yml`](https://github.com/verizonkert/paperback-kit/blob/main/.github/workflows/publish.yml) with `keep_files: true`, preserving previous versions alongside new releases.

## Usage

### Gradle (Kotlin DSL)

Add the repository to `settings.gradle.kts` (or `build.gradle.kts`):
```kotlin
dependencyResolutionManagement {
    repositories {
        maven { url = uri("https://raw.githubusercontent.com/verizonkert/paperback-kit/mvn-repo/") }
    }
}
```

Add the dependency:
```kotlin
dependencies {
    implementation("com.github.verizonkert:paperback-kit:0.2.0")
}
```

### Apache Maven (`pom.xml`)

```xml
<repositories>
    <repository>
        <id>paperback-kit-mvn-repo</id>
        <url>https://raw.githubusercontent.com/verizonkert/paperback-kit/mvn-repo/</url>
    </repository>
</repositories>

<dependencies>
    <dependency>
        <groupId>com.github.verizonkert</groupId>
        <artifactId>paperback-kit</artifactId>
        <version>0.2.0</version>
    </dependency>
</dependencies>
```

## Contents

- `com/github/verizonkert/paperback-kit/<version>/` — `.jar`, `-sources.jar`, `-javadoc.jar`, `.pom`, `.module`, and checksums (`.md5`, `.sha1`, `.sha256`, `.sha512`)
- `com/github/verizonkert/paperback-kit/maven-metadata.xml` — Published version metadata

For source code and full documentation, see the [`main`](https://github.com/verizonkert/paperback-kit/tree/main) branch and [Wiki](https://github.com/verizonkert/paperback-kit/wiki).
