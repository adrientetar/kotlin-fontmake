# Contributing

To build this library locally, you need:

- JDK 21 or higher
- [uv] in your `PATH` (used to create/manage the Python venv and install build deps)
- A native build toolchain suitable for Nuitka on your OS (compiler/linker)
- On Linux: `patchelf` (required by Nuitka for onefile/standalone builds)

The build uses a few environment variables you can override:

- `PYTHON_VERSION` (default: `3.14`)
- `FONTMAKE_VERSION` (default: `3.12.2`)
- `NUITKA_VERSION` (default: `4.4`)
- `UV_PATH` (default: `uv`) if `uv` is not on your `PATH`

```bash
# Build the library (also builds the current-platform native fontmake binary)
./gradlew build

# Run Kotlin tests
./gradlew test

# Publish to Maven Local (~/.m2/repository)
./gradlew publishToMavenLocal
```

Integration tests run the binary from the packaged JAR. To run only the unit tests, without building the binary:

```bash
./gradlew test -x createVenv -x installNuitkaDependencies -x buildFontmakeBinary -x copyNativeBinary
```

## Releasing

1. Bump `VERSION_NAME` in `gradle.properties` and merge to `main`.
2. Push a tag: `git tag vX.Y.Z && git push origin vX.Y.Z`.
3. The Release workflow builds and tests each platform, then publishes to Maven Central and creates a GitHub release.

[uv]: https://docs.astral.sh/uv/getting-started/installation/
