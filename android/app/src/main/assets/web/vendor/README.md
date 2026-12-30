# Vendored libraries

Served as-is from the APK (no build step). Each file is byte-identical to the one in the npm
package named below; the tarball was checked against the registry's `dist.integrity` (SHA-512)
before extraction. To update: fetch the new tarball into an empty directory, verify its integrity,
copy the same files, update this table and the hashes.

| Library | Version | License | npm tarball (integrity verified) | Files here |
|---|---|---|---|---|
| marked | 18.4.4 | MIT (`LICENSE.marked.txt`) | `marked-18.4.4.tgz` (`sha512-ckL5Z3LC…PbGkA==`) | `marked.esm.js` (from `lib/`) |
| DOMPurify | 3.5.2 | MPL-2.0 OR Apache-2.0, used under Apache-2.0 (`LICENSE.dompurify.txt`) | `dompurify-3.5.2.tgz` (`sha512-RvrJuC66…94azOg==`) | `purify.min.js` (from `dist/`; UMD, sets `globalThis.DOMPurify` when imported as a module) |
| qrcode-generator | 2.0.4 | MIT (`LICENSE.qrcode-generator.txt`; stated in the file's header, the package has no licence file) | `qrcode-generator-2.0.4.tgz` (`sha512-mZSiP6Rn…r8Z9g==`) | `qrcode.mjs` (from `dist/`; ES module, used by the admin page) |
| highlight.js | 11.13.0 | BSD-3-Clause (`LICENSE.highlight.js.txt`) | `@highlightjs/cdn-assets-11.13.0.tgz` (`sha512-MLjGCvvX…HjYJPg==`) | `highlight/core.min.js`, `highlight/languages/*.min.js` (from `es/`; ES modules) |

Full integrity strings:
- marked: `sha512-ckL5Z3LCJOwBqkBvc8CyXeLTQEuudO3UPs7aqAt//ffRQX8vsX/T5aIHmyl4ppMXUwQbZCRzGCQVtlYRgPbGkA==`
- dompurify: `sha512-RvrJuC66vrhoj+qX7KJCM8b4831WYkav0NakRZhnAT283CIBYTfl87wAkqO6r9OPKJDoaNcMexNQRIDW94azOg==`
- qrcode-generator: `sha512-mZSiP6RnbHl4xL2Ap5HfkjLnmxfKcPWpWe/c+5XxCuetEenqmNFf1FH/ftXPCtFG5/TDobjsjz6sSNL0Sr8Z9g==`
- @highlightjs/cdn-assets: `sha512-MLjGCvvXhQmBPuCFA0UWl7FGwL8mAsHASG6XJ2PdEq2ZGy/bVwEZRejnUIWzvfbtxUFR0ULNYU0jaw6pHjYJPg==`

highlight.js languages: bash, c, cpp, css, diff, dockerfile, go, ini (also TOML), java, javascript,
json, kotlin, makefile, markdown, plaintext, python, rust, shell, sql, typescript, xml (also HTML,
SVG), yaml. The colour theme is Carapace's own (`../app.css`), not a vendored one.

Total: about 250 KB (qrcode-generator 52 KB, loaded only by the admin page).

## SHA-256

```
a11b69ef5879d859679ce390dad18a481e57bbb34095d6b4634781add058fad9  marked.esm.js
4393b00a2550753ce7ea2b54034f88d9a0759242af9d28c4315823ee52aaf4f9  purify.min.js
ea91d7118a5395289170da848b7c6758b996163bfbccf312591ab65a4911b7c0  qrcode.mjs
5a22403901f1dd2b8c1d3e38792c197fc5a05cbad9ee34d1e0fda8465d072284  highlight/core.min.js
995517f5d89031cc176069b44289f76ee6f4d5652d32cfbf8881b774145cf53a  highlight/languages/bash.min.js
90b87b2efd05ecabcb2bc35f6bdd8689429b8e958dfccafe20881343ab6025fa  highlight/languages/c.min.js
75f0a301405e9b03bab059db60820cd6ac915a5ab6080b6263df17bf2a8593d9  highlight/languages/cpp.min.js
cfe24e16732083d5964ad6b590ce6a70db244ec23c74160edbb88b6f1e800fed  highlight/languages/css.min.js
72e4c790a627e0217f1d4982120761d3c6c8ba716e7132f7199a4aedea946dab  highlight/languages/diff.min.js
bfd0d29164d807ab901fe65ea1d6ea951f8b92af7d525bc8671a6cf60730bd2a  highlight/languages/dockerfile.min.js
ec4c46c8f1b63ec2e02acdf3458e6a3f20ca18bcaf24d7a7adb5157f840364dd  highlight/languages/go.min.js
432b5931383fd9aecaa0db255464bdec018f9551fc999fee2698d9b3303549e0  highlight/languages/ini.min.js
9e9eff14d24046cffeb70021ecbae5b99a1d3050297729e6a8f32729f9e137d8  highlight/languages/java.min.js
6feabc4fba1813e507a42d879f4c9f63e7b956f8d4626b88663af30cad75165e  highlight/languages/javascript.min.js
dd4c2be1d823c2f070684a9b050caf8946cd360bb6ef273f55f7d051a5ffebc8  highlight/languages/json.min.js
5bebe2a845c906a5fe39f4fab27716f638ce08eca5cdc9a6ce3f1df2c9db43b9  highlight/languages/kotlin.min.js
6dd7fcd0eeb352d572d1596c314e322f2fde7a2a461d070df696a0a887ccafd7  highlight/languages/makefile.min.js
188c792d27e308d7fb37cfbb2ffe36bf90d7d96e74cdbdd4590e582cabea7940  highlight/languages/markdown.min.js
c5727f48ad716e49e4ffa425258cca638441c0e7957f46ebec98a371a6240cbd  highlight/languages/plaintext.min.js
f192cfb8ceedae07453a783004f0ce6318c2ad66072de39b453d391c940ac32e  highlight/languages/python.min.js
e979e3a4a92b3d7f7d505a19d3ff27ef3206257f6ced20efe86666de941bf6a6  highlight/languages/rust.min.js
054da8b2ebba21e82b2d5af4131153414d20dcc0592491ca121f02f61dcb0b5a  highlight/languages/shell.min.js
3be5bd95017cf1a1f1cf6b8217acd19a7f7d353c311af17ac78b5c7d3a1b4adb  highlight/languages/sql.min.js
0dde74c913fd633c695c9682b0b4ac735ff4e0971645531b1ac03066ea0cfe35  highlight/languages/typescript.min.js
79845be5acbff51a0528939f0079603b544c8789867613f798066fa9022002b3  highlight/languages/xml.min.js
036f81efb13a856dafb418983704d93697b91041298108d788d520a8f397a0b0  highlight/languages/yaml.min.js
```
