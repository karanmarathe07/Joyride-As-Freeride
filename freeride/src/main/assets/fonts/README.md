# Bundled handwritten fonts

All fonts are bundled locally under the SIL Open Font License 1.1. Their OFL texts are next
to each font file. No remote font is downloaded at runtime.

| File | Family | Source | Notes |
| --- | --- | --- | --- |
| `Kalam-Regular.ttf` | Kalam Regular | Google Fonts (Kalam) | Default sketch label font; supports Latin and Devanagari. |
| `Kalam-Bold.ttf` | Kalam Bold | Google Fonts (Kalam) | Step numbers and emphasized labels. |
| `Caveat-Variable.ttf` | Caveat (wght axis) | Google Fonts (Caveat) | Optional alternate ink label font. |
| `PatrickHand-Regular.ttf` | Patrick Hand | Google Fonts (Patrick Hand) | Optional alternate print label font. |

`Kalam-OFL.txt`, `Caveat-OFL.txt` and `PatrickHand-OFL.txt` are the upstream license texts.
Text that contains math symbols, emoji or scripts not covered by the selected handwriting font
falls back to the platform sans-serif typeface; this is decided by `FontSelector` before the
typeface is requested. Handwritten labels are rendered with a typeface and a short fade/reveal,
which is not the same as reconstructing letters stroke by stroke.
