# Live check: sign-in with Apple and Google

`social_live.py` runs sign-in with Apple and Google end to end on this machine: this server and
Hinata Connect (`../hinata-gateway`) from source, an OpenID mock provider standing in for Apple
and Google, its own MongoDB and Mailpit. Nothing touches a real provider or a running instance.

```bash
python3 tools/social-live/social_live.py            # from hinata-server/
python3 tools/social-live/social_live.py --keep     # leave the stack running afterwards
```

It needs Docker, Java 25 and `openssl`; Python's standard library is enough. The first run
builds both jars (`bootJar`), which takes a few minutes; each runs with `-Xmx768m`.

## What it does

1. Starts `mongo` (127.0.0.1:27117), `mailpit` (SMTP 11125, UI 18125) and
   `mock-oauth2-server` (18190) as containers named `social-live-*`, and a small stand-in for
   Apple's token and revoke endpoints (18191) that counts revokes.
2. Builds and runs the gateway (18180, in-memory store) and the server (18181, database
   `hinata_social_live`) with keys made for this run only. They live in the processes'
   environment and are never written to disk.
3. Enrols the server at the gateway as an operator would: portal account, instance, enrolment
   token pasted into the admin area, domain check against `/.well-known/hinata-connect-challenge`.
4. Walks the cases and prints one line per check:
   - switches on, `/api/v1/meta` offers Apple and Google
   - every way back from the server carries `iss`, the server's origin
   - a new account with Apple in the browser (relay address, name from Apple)
   - the same person again through the app's own sheet (native path, nonce bound to the
     server's origin); a token for the bare nonce is refused
   - a first sign-in with Google waiting for approval while approval is on
   - an address that belongs to an account is not taken over
   - cancelling at Connect
   - an invitation completed with Google
   - linking Google from inside an account (password asked), signing in with it, removing it
   - two-factor after a native sign-in; two-factor set up in the current session does not
     confirm a link, in a later session a recovery code does
   - no mail to Apple's relay while this server's sender is not registered there
   - deleting the account revokes both of Apple's grants (browser and app)
5. Stops everything it started, unless `--keep`.

The process logs go to `$TMPDIR/social-live/` (`--logs` to change). The exit code is 0 only
when every check passed.

## The mock

The mock answers every Apple token request with one identity (`MOCK_CONFIG` in the script), so
all Apple steps are the same person. Google's account chooser (`prompt=select_account`) shows
the mock's login form; the script posts a subject and claims there for each Google person.
Apple's token endpoint takes a code from the device without a redirect URI while the mock
insists on one; the stand-in adds it, as the gateway's own end-to-end test does.
