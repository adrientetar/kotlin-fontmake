<div align="center">

kotlin-fontmake
===============

**Kotlin wrapper for [fontmake](https://github.com/googlefonts/fontmake), Google's Python font compiler.**

[![Kotlin](https://img.shields.io/badge/Language-Kotlin-7f52ff.svg)](https://kotlinlang.org/)
[![Apache 2.0](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE.txt)
[![Maven central](https://img.shields.io/maven-central/v/io.github.adrientetar/kotlin-fontmake?color=brightgreen)](https://central.sonatype.com/artifact/io.github.adrientetar/kotlin-fontmake)

</div>

[fontmake](https://github.com/googlefonts/fontmake) compiles fonts from various sources (`.glyphs`, `.ufo`, `.designspace`) into binaries (`.otf`, `.ttf`). It supports static instances and variable fonts with both TrueType and CFF/CFF2 outlines.

It bundles fontmake as a native binary for macOS (ARM64/x64), Linux (ARM64/x64) and Windows (x64), so no Python installation is required.

## Installation

Requires Java 21 or later.

```kotlin
repositories {
    mavenCentral()
}

val fontmakeVersion = "1.1.0"
val fontmakeTarget = run {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()

    val osPart = when {
        "mac" in os || "darwin" in os -> "macos"
        "windows" in os -> "windows"
        else -> "linux"
    }
    val archPart = when (arch) {
        "aarch64", "arm64" -> "arm64"
        else -> "x64"
    }
    "$osPart-$archPart"
}

dependencies {
    implementation("io.github.adrientetar:kotlin-fontmake:$fontmakeVersion")
    runtimeOnly("io.github.adrientetar:kotlin-fontmake:$fontmakeVersion:$fontmakeTarget")
}
```

## Usage

### Basic Compilation

```kotlin
import io.github.adrientetar.fontmake.*

// Compile a .glyphs file to OTF and TTF (the default formats)
val result = FontMake.compile("/path/to/MyFont.glyphs")

when (result) {
    is CompilationResult.Success -> {
        for (font in result.fonts) {
            println("Created: ${font.path}")
        }
    }
    is CompilationResult.Error -> {
        println("Failed: ${result.message}")
        println(result.output)
    }
}
```

Each `CompiledFont` has the output file's `path` and `name`.

### With Options

```kotlin
import kotlin.time.Duration.Companion.minutes

// Variable fonts and interpolated static instances from a designspace
// (the UFO masters live next to the .designspace file)
val variable = FontMake.compile(
    sourcePath = "/path/to/MyFont.designspace",
    options = CompileOptions(
        formats = setOf(OutputFormat.VARIABLE, OutputFormat.WOFF2_VARIABLE, OutputFormat.OTF),
        interpolateInstances = true,
        outputDir = "/path/to/output",
    ),
)

// Autohinted TTF with a timeout
val hinted = FontMake.compile(
    sourcePath = "/path/to/MyFont.ufo",
    options = CompileOptions(
        formats = setOf(OutputFormat.TTF),
        outline = OutlineOptions(autohint = true),
        outputDir = "/path/to/output",
        timeout = 5.minutes,
    ),
)
```

Sources can be `.ufo`, `.ufoz`, `.designspace`, `.glyphs` or `.glyphspackage`. Variable and interpolatable formats need a multi-master source (`.designspace` or `.glyphs`).

Without `outputDir`, fonts go into fontmake's usual folders (`master_ttf/`, `instance_otf/`, ...) next to the source.

### Outline Options

| Option | fontmake flag | Default |
|--------|---------------|---------|
| `removeOverlaps` | `--keep-overlaps` when `false` | fontmake default (remove for static fonts) |
| `flattenComponents` | `-f` | `false` |
| `autohint` | `--autohint` / `--no-autohint`; when `true`, also otfautohint on CFF/CFF2 | fontmake default |
| `subroutinize` | `--optimize-cff 2` / `--optimize-cff 1` | fontmake default (subroutinize) |
| `productionNames` | `--production-names` / `--no-production-names` | fontmake default (on) |
| `overlapFlags` | post-processing: sets `OVERLAP_SIMPLE`/`OVERLAP_COMPOUND` on every TrueType glyph | `false` |
| `extraArgs` | passed through verbatim | none |

Outline options apply to every format they affect (e.g. `subroutinize` only to CFF). For different options per format, call `compile` once per set of options. Interpolatable masters are not autohinted.

### Errors

`CompilationResult.Error` has a one-line `message`, the full log (`output`), a `kind` separating source errors from installation problems, and feature-file error locations (`diagnostics`).

### Cancellation

`compile` blocks. Interrupting the thread kills fontmake and cleans up its temporary files. From coroutines, use `runInterruptible` so cancelling the coroutine cancels the build:

```kotlin
val result = runInterruptible(Dispatchers.IO) {
    FontMake.compile(path, options)
}
```

## Output Formats

| Format | Description |
|--------|-------------|
| `OTF` | Per-master OTF with CFF outlines |
| `TTF` | Per-master TTF with TrueType outlines |
| `OTF_CFF2` | Per-master OTF with CFF2 outlines |
| `VARIABLE` | TrueType variable font |
| `VARIABLE_CFF2` | CFF2 variable font |
| `OTF_INTERPOLATABLE` | OTF binaries for merging into variable font |
| `TTF_INTERPOLATABLE` | TTF binaries for merging into variable font |
| `UFO` | Convert Glyphs sources to UFO |

Prefix `TTF`, `OTF`, `VARIABLE` or `VARIABLE_CFF2` with `WOFF_` or `WOFF2_` for web fonts, e.g. `WOFF2_VARIABLE`. Only the requested formats are returned.

## How It Works

Each platform JAR contains fontmake, Python and all dependencies as a single ~25 MB executable built with [Nuitka], run as a subprocess. The first compile copies it out of the JAR and unpacks about 100 MB, so only that compile is slow. Both go into the user cache directory (`~/.cache/kotlin-fontmake` on macOS and Linux, `%LOCALAPPDATA%\kotlin-fontmake` on Windows), one folder per version, and are safe to share between processes. Old versions' folders are not removed automatically.

Current bundle: fontmake 3.12.2 and otfautohint from afdko 5.0.1, on Python 3.14, built with Nuitka 4.4.

### Using your own binary

Set the `io.github.adrientetar.fontmake.binary` system property (`FontMake.BINARY_PATH_PROPERTY`) to use a binary your app ships itself, e.g. inside a signed macOS app bundle.

[Nuitka]: https://github.com/Nuitka/Nuitka
