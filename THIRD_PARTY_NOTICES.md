# Third-Party Notices

**Triage** is a derivative work built on top of **Afterbeep** and open-source libraries listed below.

---

## Afterbeep (Upstream Base)

Repository: https://github.com/agarwalvivek29/afterbeep

```text
MIT License

Copyright (c) 2026 Vivek Agarwal

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

## Open-Source Libraries

- **libadb-android** — https://github.com/MuntashirAkon/libadb-android (Apache-2.0 / GPL-3.0)
- **OkHttp** — https://github.com/square/okhttp (Apache-2.0)
- **Bouncy Castle** — https://www.bouncycastle.org/ (MIT)
- **Conscrypt** — https://github.com/google/conscrypt (Apache-2.0)
- **AndroidX & Jetpack Compose** — https://source.android.com/ (Apache-2.0)

---

## Architectural Reference

Several audio/overlay design patterns (such as the `UplinkRoute` watchdog, `StereoWave` clock-sync recording, and `TYPE_ACCESSIBILITY_OVERLAY` floating pill) were inspired by community research including `phone-receptionist` and Shizuku-style shell-user patterns.
