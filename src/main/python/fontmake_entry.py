#!/usr/bin/env python3
"""
Entry point for the bundled fontmake binary.

This script wraps fontmake and adds a few helper commands used by the Kotlin
wrapper:

    fontmake --compress <woff|woff2> <input> <output>
    fontmake --set-overlap-flags <font>...
    fontmake --autohint-cff [--no-subroutinize] <font>...

Anything else is passed through to fontmake unchanged.

The helpers live here to reuse the fontTools bundled with fontmake.
"""
import sys


def compress_font(format_type, input_path, output_path):
    """Compress a font file to WOFF or WOFF2 format."""
    from fontTools.ttLib import TTFont

    if format_type == 'woff':
        font = TTFont(input_path)
        font.flavor = 'woff'
        font.save(output_path)
    elif format_type == 'woff2':
        from fontTools.ttLib.woff2 import compress
        compress(input_path, output_path)
    else:
        print(f'Unknown compression format: {format_type}', file=sys.stderr)
        return 1
    return 0


def set_overlap_flags(paths):
    """Set Apple's overlap flags on every glyph of TrueType fonts; CFF fonts are skipped."""
    from fontTools.ttLib import TTFont
    from fontTools.varLib.instancer import setMacOverlapFlags

    for path in paths:
        font = TTFont(path)
        if 'glyf' not in font:
            continue
        setMacOverlapFlags(font['glyf'])
        font.save(path)
        print(f'Set overlap flags: {path}')
    return 0


def autohint_cff(args):
    """Hint CFF/CFF2 fonts in place with otfautohint, then re-subroutinize them."""
    from afdko.otfautohint.__main__ import main as otfautohint
    from cffsubr import subroutinize
    from fontTools.ttLib import TTFont

    resubroutinize = '--no-subroutinize' not in args
    paths = [a for a in args if a != '--no-subroutinize']
    for path in paths:
        # One process: no multiprocessing pool in a compiled binary. Hint stems even
        # when the font has no alignment zones (postscriptBlueValues).
        if otfautohint(['--processes', '1', '--no-zones-stems', path]):
            print(f'otfautohint failed: {path}', file=sys.stderr)
            return 1
        # Hinting flattens the charstrings.
        if resubroutinize:
            font = TTFont(path)
            subroutinize(font)
            font.save(path)
        print(f'Autohinted: {path}')
    return 0


def main():
    args = sys.argv[1:]

    if args and args[0] == '--compress':
        if len(args) != 4:
            print('Usage: fontmake --compress <woff|woff2> <input> <output>', file=sys.stderr)
            return 1
        return compress_font(args[1], args[2], args[3])

    if args and args[0] == '--set-overlap-flags':
        return set_overlap_flags(args[1:])

    if args and args[0] == '--autohint-cff':
        return autohint_cff(args[1:])

    use_bundled_ttfautohint()
    from fontmake.__main__ import main as fontmake_main
    return fontmake_main()


def use_bundled_ttfautohint():
    """fontmake runs `sys.executable -m ttfautohint`, which a compiled binary can't do."""
    import fontmake.ttfautohint
    from ttfautohint import _executable_path

    fontmake.ttfautohint._which_ttfautohint = lambda: [_executable_path()]


if __name__ == '__main__':
    raise SystemExit(main())
