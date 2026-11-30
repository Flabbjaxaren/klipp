# Klipp's website

The pages behind https://klipp.gendutvideo.com/ (GitHub Pages, branch gh-pages; `CNAME` names the domain) – the link for the Google Play listing, and the privacy policy
Play asks for (`privacy.html`, Swedish `sv/integritet.html`).

Plain HTML, one stylesheet and one small script; no build step. The look is the app's own: its surfaces and lime accent
(`Theme.kt`), the timeline's clip colours, and the two bundled typefaces (`assets/fonts`, SIL OFL 1.1, made from
`app/src/main/res/font`).

- **Preview:** open the pages through any static file server (fonts are not loaded from `file://`).
- **Publish:** GitHub Pages serves the `gh-pages` branch, made from this folder:
  `git subtree split --prefix site -b gh-pages` and push that branch. The domain is a CNAME record (klipp → flabbjaxaren.github.io).
- **When Klipp is on Google Play:** in `index.html` and `sv/index.html`, link the two “coming soon” pills (hero and
  closing section) to the store page and make them the primary buttons.
- **Screenshots:** `assets/img/*.webp`, made from `docs/screenshots` (720 px wide); the timeline band's thumbnails are
  crops of the same pictures.
