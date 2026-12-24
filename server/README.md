# Deployment server

Optional. Overdub works with a [folder of plain files](../README.md#bring-it-to-the-app). Use this server if you want to give an update to a few devices first, watch how it does, and stop it.

- **Plan:** 1 %, then 10 %, then everybody. Or your staff first. Each step takes some hours and can wait for your approval.
- **It pauses by itself** if too many devices go back from the update, or if a signal of your app gets worse with it.
- **Take back** with one click. The server does not have your key and does not need it for that.
- **See** who runs what, and where an update crashes, down to its functions.
- **No setup of rights:** whoever can push to the repository of an app manages its rollouts.

[The proposal](../docs/proposals/rollouts.md) explains the protocol, and [ADR 0010](../docs/decisions/0010-optional-deployment-server.md) the reasons.

## Run it

```sh
openssl rand -hex 24   # the admin token; keep it, you sign in with it
docker run -p 3000:3000 -v overdub:/data \
  -e OVERDUB_URL=https://overdub.example.com -e OVERDUB_ADMIN_TOKEN=… \
  ghcr.io/bierdav/overdub-server:main
```

Put a proxy with HTTPS in front of it, and let it limit how often one address may send a `check-in`: these come from the apps, so nobody has to sign in for them. Without Docker, `./gradlew :backend:installDist` in this folder builds it into `backend/build/install/backend`. It needs Java 21.

| Variable | |
| --- | --- |
| `OVERDUB_URL` | where browsers and apps find the server |
| `OVERDUB_ADMIN_TOKEN` | signs in without a provider, and may do everything |
| `DATABASE_URL` | `postgres://user:password@host/name`, or `jdbc:sqlite:/data/overdub.db` |
| `HOST`, `PORT` | `127.0.0.1` and `3000`; the image listens on `0.0.0.0` |

## Sign in, with your repositories

The server uses OpenID Connect. With [Logto](https://logto.io) as the provider, the GitHub and Gitea accounts that a user has linked there come along, so all repositories are there after the sign-in. Those that contain a release of Overdub are at the top. The variables are the same as those of Schmäh:

| Variable | |
| --- | --- |
| `OAUTH_PROVIDER` | `quickme` sets issuer and name |
| `OAUTH_ISSUER`, `OAUTH_PROVIDER_NAME` | for another provider |
| `OAUTH_CLIENT_ID`, `OAUTH_CLIENT_SECRET` | of the application at the provider. Its redirect URI is `<OVERDUB_URL>/api/auth/callback` |
| `OAUTH_SESSION_SECRET` | encrypts sessions. If it changes, everybody signs in again. Without it, the admin token is used |
| `OAUTH_SCOPES`, `OAUTH_REDIRECT_URI`, `GITEA_URL` | if the defaults do not fit |

The application at the provider needs the scope `identities` and refresh tokens, and the provider has to store the tokens of the Git accounts.

## Use it in an app

1. Connect the app in the console and paste its public key.
2. Use the address that the console shows, `https://overdub.example.com/<app>`, in `Updates.download`.
3. Publish. In GitHub Actions no token is needed, only `permissions: id-token: write`:

```sh
overdub publish build/overdub/patch/*/update.ovd --key overdub.key --server https://overdub.example.com/shop
```

Taking a rollout back returns to the app as it was shipped, also without earlier updates. If you have published some, pass the last one with `--before old/update.ovd`, one for each build.

Call `Updates.download` once more after `Updates.worked()`. Then the server knows about it now, and not only after the next start.

## The desktop console

`./gradlew :desktop:run` in this folder starts the same console as an app. In the browser, click on your name and choose “Use the desktop app” to sign it in. It is itself an app with Overdub: with `-Doverdub.key=<public key> -Doverdub.server=<address of the app>` it takes its updates from a deployment server.

## Work on it

| Folder | |
| --- | --- |
| `backend` | Ktor, with SQLite or PostgreSQL |
| `shared` | what both sides send to each other |
| `ui` | the console, in Compose |
| `web`, `desktop` | the two apps around it |

```sh
./gradlew :backend:run                    # with OVERDUB_ADMIN_TOKEN=test
./gradlew :backend:test -Pconsole=off     # without building the web console
OVERDUB_TEST_DATABASE=postgres://… ./gradlew :backend:test   # deletes the apps in it
```
