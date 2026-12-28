# Third-party components

Rackly's own code is MIT-licensed (see `LICENSE`). The APK also contains the components below under their own licenses.

| Component | Use in Rackly | License |
|---|---|---|
| [OpenVPN](https://github.com/OpenVPN/openvpn) via [ics-openvpn](https://github.com/schwabe/ics-openvpn) | OpenVPN client, run as a separate process (`libovpnexec.so`) | GPL-2.0 (source: the projects linked; built by `native/build-openvpn.sh`) |
| [LZO](https://www.oberhumer.com/opensource/lzo/) | compression inside OpenVPN | GPL-2.0 |
| [LZ4](https://github.com/lz4/lz4) | compression inside OpenVPN | BSD-2-Clause |
| [OpenSSL](https://www.openssl.org/) | crypto inside OpenVPN | Apache-2.0 |
| [wireguard-go](https://git.zx2c4.com/wireguard-go) | built-in WireGuard (`native/wgnet`) | MIT |
| [gVisor](https://github.com/google/gvisor) netstack | user-space TCP/IP for WireGuard | Apache-2.0 |
| [sshj](https://github.com/hierynomus/sshj) | SSH and SFTP | Apache-2.0 |
| [Bouncy Castle](https://www.bouncycastle.org/) | crypto, key formats | MIT (Bouncy Castle License) |
| [OkHttp](https://github.com/square/okhttp) | HTTP | Apache-2.0 |
| [SnakeYAML Engine](https://bitbucket.org/snakeyaml/snakeyaml-engine) | kubeconfig parsing | Apache-2.0 |
| [jsonata-java](https://github.com/dashjoin/jsonata-java) (vendored, patched for Android 10) | JSONata in Pult | Apache-2.0 (`app/src/main/java/com/dashjoin/jsonata/LICENSE-jsonata-java.txt`) |
| [xterm.js](https://github.com/xtermjs/xterm.js) | terminal | MIT (`app/src/main/assets/terminal/LICENSE-xterm.txt`) |
| [ZXing](https://github.com/zxing/zxing) | QR codes | Apache-2.0 |
| AndroidX, Jetpack Compose, Kotlin, kotlinx.coroutines | app framework | Apache-2.0 |
| Google Play services code scanner | QR scanning | Android SDK License |
