#!/system/bin/sh
# Reset the RTL-SDR dongle (USB 0bda:2838) without rebooting the Pi.
# Use when the radio connects but gets no samples (FM silent, no log lines),
# e.g. after installing a new build while the radio was playing.
# Run as root (PuTTY session "Pi4"): sh reset_dongle.sh
# Then force-stop CarPi Radio and the SDR driver and open CarPi Radio again.
found=0
for d in /sys/bus/usb/devices/*; do
    if [ "$(cat "$d/idVendor" 2>/dev/null)" = "0bda" ] && [ "$(cat "$d/idProduct" 2>/dev/null)" = "2838" ]; then
        found=1
        echo "Resetting dongle at $d"
        echo 0 > "$d/authorized"
        sleep 2
        echo 1 > "$d/authorized"
        echo "Done"
    fi
done
[ $found = 1 ] || echo "Dongle (0bda:2838) not found on USB"
am force-stop io.github.carrisma1978.carpiradio
am force-stop marto.rtl_tcp_andro
echo "CarPi Radio and the SDR driver stopped - open CarPi Radio again"
