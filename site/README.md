# Klipp's website

The pages behind https://flabbjaxaren.github.io/klipp/ – the link for the Google Play listing, and the privacy policy
Play asks for (`privacy.html`, Swedish `sv/integritet.html`).

Plain HTML, one stylesheet and one small script; no build step. The look is the app's own: its surfaces and lime accent
(`Theme.kt`), the timeline's clip colours, and the two bundled typefaces (`assets/fonts`, SIL OFL 1.1, made from
`app/src/main/res/font`).

- **Preview:** open the pages through any static file server (fonts are not loaded from `file://`).
- **Publish:** GitHub Pages serves the `gh-pages` branch, made from this folder:
  `git subtree split --prefix site -b gh-pages` and push that branch.
- **When Klipp is on Google Play:** in `index.html` and `sv/index.html`, turn the “coming soon” pill in the hero into
  the primary button linked to the store page, and change the closing section's line.
- **Screenshots:** `assets/img/*.webp`, made from `docs/screenshots` (720 px wide); the timeline band's thumbnails are
  crops of the same pictures.
