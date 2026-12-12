Problem: OTLP authentication for spectro-kotlin (Android)

Context
- spectro-kotlin is an Android library. It exports traces and logs to an OTLP endpoint (Grafana Cloud).
- The OTLP endpoint requires a token to accept data. Grafana Cloud OTLP uses one long-lived API token (Basic auth: instance ID + API token).
- spectro (Rust) runs on a server, so keeping the token in server config is safe. The problem is only the mobile side.

The problem
- The Android app cannot hold the OTLP token. Anything shipped inside the APK (a token, a key, a secret) can be extracted by anyone who downloads the app. Once extracted, the token is public.
- The OTLP endpoint cannot be left open (no auth). Anyone on the internet could then send arbitrary data to it: fake telemetry, floods of junk spans, and run up cost.

So there are two bad options:
1. Embed the token in the APK. The token leaks, and anyone can write to our telemetry backend.
2. Remove auth from the endpoint. Anyone can write to it with no credential at all, which is worse than option 1.

Why it is hard
- A mobile app is an untrusted client. It cannot keep a secret.
- The OTLP backend must require auth, but the app has no safe place to keep the credential.
- Grafana Cloud does not offer short-lived or per-device-scoped tokens for OTLP. There is only one long-lived API token per stack.

What a solution must do
- Get telemetry from the app to the OTLP backend.
- Put no secret in the APK.
- Keep the OTLP endpoint authenticated (not open to the internet).

Question
- How do we get telemetry from the mobile app to the OTLP backend without putting a secret in the APK and without opening the endpoint?
