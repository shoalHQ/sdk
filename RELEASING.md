# Releasing

Every SDK has the same version, kept in `VERSION`.

```sh
python3 scripts/version.py set 0.4.0
git commit -am "Release 0.4.0" && git push
git tag v0.4.0 && git push origin v0.4.0
```

The tag starts `.github/workflows/release.yml`, which publishes to each registry whose switch is on, tags the Go
module (`go/v0.4.0`) and makes a GitHub release. A registry's switch is a repository variable set to `true` under
Settings → Secrets and variables → Actions → Variables. Secrets go on the Secrets tab of the same page.

| Registry | Package | Switch | Secrets |
|---|---|---|---|
| PyPI | `useshoal` | `PUBLISH_PYPI` | none: trusted publishing |
| npm | `@useshoal/sdk`, `@useshoal/react-native` | `PUBLISH_NPM` | `NPM_TOKEN` |
| RubyGems | `useshoal` | `PUBLISH_RUBYGEMS` | none: trusted publishing |
| crates.io | `useshoal` | `PUBLISH_CRATES` | `CARGO_REGISTRY_TOKEN` |
| Maven Central | `com.useshoal:shoal`, `com.useshoal:shoal-android` | `PUBLISH_MAVEN` | `CENTRAL_USERNAME`, `CENTRAL_PASSWORD`, `GPG_PRIVATE_KEY`, `GPG_PASSPHRASE` |
| Go | `github.com/shoalHQ/sdk/go` | none | none: read from the tag |
| Swift Package Manager | `github.com/shoalHQ/sdk` | none | none: read from the tag |
| Packagist | `useshoal/shoal` | none | none: Packagist follows the repository |

## Setting up each registry once

- **PyPI.** In your account, Publishing → Add a pending publisher: project `useshoal`, owner `shoalHQ`, repository
  `sdk`, workflow `release.yml`, environment `pypi`.
- **npm.** Create the organization `useshoal`. Then make a granular access token with read and write on the
  `@useshoal` scope and save it as `NPM_TOKEN`.
- **RubyGems.** In your account, Trusted publishers → Create a pending trusted publisher: gem `useshoal`,
  repository `shoalHQ/sdk`, workflow `release.yml`, environment `rubygems`. An API key does not work once
  multi-factor sign-in is on: each push would wait for a security key.
- **crates.io.** Sign in with GitHub, make an API token with the publish-new and publish-update scopes, and save it
  as `CARGO_REGISTRY_TOKEN`.
- **Packagist.** Sign in with GitHub and submit `https://github.com/shoalHQ/sdk`. Packagist then picks up each tag.
- **Maven Central.** At central.sonatype.com, add the namespace `com.useshoal` and prove it with the DNS TXT record
  it shows, on `useshoal.com`. Generate a user token and save its two halves as `CENTRAL_USERNAME` and
  `CENTRAL_PASSWORD`. Make a signing key, publish its public half, and save the private half and its passphrase:

  ```sh
  gpg --quick-gen-key "Shoal <sdk@useshoal.com>" ed25519 sign 3y
  gpg --keyserver keyserver.ubuntu.com --send-keys <KEY ID>
  gpg --armor --export-secret-keys <KEY ID>   # paste into GPG_PRIVATE_KEY
  ```
