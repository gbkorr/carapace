# Releasing

How a release of Carapace and OpenCarapace is made: both APKs, signed with one release key, their sources, and a GitHub release. The build environment is the one in [README.md → Building from source](../README.md#building-from-source).

## The signing key

Every release of an app must be signed with the same key: Android installs an update only over an app signed with the key that signed it, and a different key means uninstalling (and losing the app's data). Both apps use one key.

Make it once, outside the repository:

```sh
mkdir -p ~/.config/carapace-release && chmod 700 ~/.config/carapace-release
cd ~/.config/carapace-release
keytool -genkeypair -keystore carapace-release.jks -storetype PKCS12 -alias carapace \
    -keyalg RSA -keysize 4096 -validity 10950 -dname "CN=<your name>"
```

and a properties file beside it (mode 600):

```properties
storeFile=carapace-release.jks
storePassword=…
keyAlias=carapace
keyPassword=…
```

`storeFile` is relative to the properties file's folder (or absolute). The Gradle build reads the file named by the Gradle property or environment variable `CARAPACE_SIGNING` (`android/app/build.gradle` → `signingConfigs`); without it, release builds are unsigned. Back up the keystore and its password together, somewhere safe: losing them means no more updates to installed apps, and anyone who has them can sign an update that phones accept.

## Steps

1. **Version.** Raise `versionCode` (by one) and set `versionName` in `android/app/build.gradle`; commit.
2. **The public tree.** `tools/public-tree.sh` writes the tracked files, less the private paths it's configured to leave out, as a commit authored with a GitHub noreply address, and checks it (no private references or strings, no local paths or emails, Markdown links resolve, the submodule pinned).
   - First release: `tools/public-tree.sh --tag vX.Y.Z ../carapace-public` makes a fresh repository with one commit.
   - Later releases: clone the public repository (no submodules needed) and `tools/public-tree.sh --update --tag vX.Y.Z --message "Carapace X.Y.Z" ../carapace-public` replaces its files with the export and commits on top of its HEAD, so the public history is one commit per release.
3. **Build from the export**, so the APKs are exactly the published source:
   ```sh
   git clone --recurse-submodules ../carapace-public /tmp/carapace-build   # or the public repo once pushed
   cd /tmp/carapace-build && source tools/env.sh
   native/build.sh
   rootfs/bootstrap/seed.sh          # or copy in a seed.tar.xz + seed.json that match rootfs/bootstrap/seed.sha256
   (cd android && CARAPACE_SIGNING=~/.config/carapace-release/signing.properties ./gradlew --no-daemon assembleRelease)
   apksigner verify --print-certs android/app/build/outputs/apk/*/release/*.apk
   ```
   Outputs: `android/app/build/outputs/apk/{carapace,opencarapace}/release/app-<flavor>-release.apk`; rename them `Carapace-X.Y.Z.apk` and `OpenCarapace-X.Y.Z.apk`. The JVM tests (`./gradlew testDebugUnitTest`) and `node --test tests/web/` run there too.
4. **The sources** ([licensing.md → Source for the APK](licensing.md#source-for-the-apk)), from the same clone:
   - `tools/source-archive.sh --tarballs carapace-X.Y.Z-source.tar.xz carapace-X.Y.Z`: the repository with `native/proot` and the third-party tarballs.
   - `rootfs/bootstrap/seed-sources.sh`: the seed's Debian sources, `rootfs/bootstrap/out/seed-sources-<snapshot>.tar` (about 400 MB). It changes only when the seed's snapshot moves; a rerun fetches only what's missing (`--out` can point at an earlier run's `sources/`).
   - `sha256sum` of every asset into `SHA256SUMS`.
5. **Smoke test on a phone.** Debug builds are signed with the debug key, so uninstall the debug apps first (`adb uninstall io.github.gbkorr.carapace`, and `io.github.gbkorr.opencarapace`; this deletes their data, the Linux system included), then `adb install` the release APKs. In each app: Start server, let the Linux system build, sign in (Carapace), pair a browser, run a turn, open a file and a site preview. The device tests ([tests/README.md](../tests/README.md)) install the debug APK with `adb install -r`, which a release install refuses (another key): run them before uninstalling the debug apps, and to go back to debug builds afterwards, uninstall the release apps.
6. **Publish** (with the GitHub CLI, `gh auth login` first):
   ```sh
   cd ../carapace-public
   gh repo create gbkorr/carapace --public --description "Claude Code on an Android phone, used from any browser on the LAN"   # first release only
   git remote add origin https://github.com/gbkorr/carapace.git                                                                 # first release only
   git push -u origin main && git push origin vX.Y.Z
   gh release create vX.Y.Z --repo gbkorr/carapace --verify-tag --draft --title "Carapace X.Y.Z" --notes-file release-notes.md \
       Carapace-X.Y.Z.apk OpenCarapace-X.Y.Z.apk carapace-X.Y.Z-source.tar.xz seed-sources-<snapshot>.tar SHA256SUMS
   ```
   Check the draft on GitHub, then publish it. The release notes say which file is which, that the seed's and proot's sources are the attached archives, and the signing certificate's SHA-256 (`apksigner verify --print-certs`), so users can check an APK.
7. **The repository's security settings** (first release only):
   ```sh
   gh api -X PUT repos/gbkorr/carapace/private-vulnerability-reporting
   gh api -X PATCH repos/gbkorr/carapace --input - <<'EOF'
   {"security_and_analysis": {"secret_scanning": {"status": "enabled"},
                              "secret_scanning_push_protection": {"status": "enabled"}}}
   EOF
   gh api repos/gbkorr/carapace --jq .security_and_analysis
   ```
   Private vulnerability reporting is what [SECURITY.md](../SECURITY.md) points reporters to.
