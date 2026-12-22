# GoDSpeeD
## HD update checklist
- [x] Replace startup artwork with the new GoDSpeeD HD illustration.
- [x] Add luminous, metallic live gauges for speed, RPM, max speed, trip distance, coolant temperature, and poll rate.
- [x] Preserve custom colors, saved gauge layout, GPS, demo, and HUD mirror controls.
- [x] Compile and verify signed APK locally; run instrument renderer and data-conversion checks.
- [ ] Verify complete Android dashboard and drag interactions on the phone.
- [ ] Verify XTOOL A30M pairing, vendor protocol, and real vehicle readings; inspect adapter diagnostics without assuming ELM327 compatibility.

- [x] Replace the GoDSpeeD Android launcher and in-app menu icon with the matching HD gold/cyan/red badge.
- [x] Add A30M Test mode: pairs over Classic Bluetooth (SPP) or Bluetooth LE, lists GATT services and characteristics, and logs raw ATI and ATZ replies.

## A30M Test mode
1. Open the GoDSpeeD menu and tap **A30M Test**. The log panel opens.
2. Choose **Classic Bluetooth (SPP)** or **Bluetooth LE (GATT)**.
3. Pick the adapter from the list and accept Android pairing if asked.
4. Wait for "A30M test done".
5. Open the menu and tap **Copy adapter log**. The log shows the GATT list and the raw text and hex replies to `ATI` and `ATZ`.
