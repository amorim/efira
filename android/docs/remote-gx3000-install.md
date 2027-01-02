# Using Efira with the Intelbras GX 3000

The **Intelbras GX 3000** (`IPQ5018` + `SDX62`) works with Efira out of the box using the custom OpenWrt fork, with no manual binary installation required.

---

## 1. Install the OpenWrt Fork

Flash your GX 3000 with the OpenWrt fork available at:

- https://github.com/amorim/gx3000-openwrt

Follow the installation instructions in that repository to get OpenWrt running on the router.

---

## 2. Enable Diagnostics on the Router

1. Open the router's OpenWrt web interface (LuCI).
2. Go to **Modem > Diagnostics**.
3. Enable diagnostics to expose the TCP port used by Efira.

---

## 3. Add the GX 3000 in Efira

1. Connect your Android phone to the GX 3000's Wi-Fi / LAN.
2. Open Efira → **Settings** → **Remote Modems** → **Add**.
3. Fill in:
   - **Name:** `GX 3000` (or any label you prefer)
   - **Type:** **Qualcomm**
   - **Host / IP:** Your GX 3000's LAN IP (for example `192.168.1.1`)
   - **Port:** The TCP port configured under **Modem > Diagnostics** (default `43555`)
4. Tap **Save** and select **GX 3000** (or switch to it from the device switcher pill in the top bar).
