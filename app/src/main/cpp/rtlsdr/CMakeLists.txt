# Built-in SDR driver (build 48): librtlsdr + libusb (see SOURCE.txt) and the JNI
# bridge carpi_usb.cpp, as libcarpisdr.so. Kept in its own directory so welle.io's
# include paths (it has its own config.h) don't leak into libusb.
set(R ${CMAKE_CURRENT_SOURCE_DIR})

add_library(cpusb STATIC
    ${R}/libusb/libusb/core.c ${R}/libusb/libusb/descriptor.c ${R}/libusb/libusb/hotplug.c
    ${R}/libusb/libusb/io.c ${R}/libusb/libusb/sync.c ${R}/libusb/libusb/strerror.c
    ${R}/libusb/libusb/os/linux_usbfs.c ${R}/libusb/libusb/os/events_posix.c
    ${R}/libusb/libusb/os/threads_posix.c ${R}/libusb/libusb/os/linux_netlink.c)
target_include_directories(cpusb PRIVATE ${R}/libusb/android ${R}/libusb/libusb/os
                                 PUBLIC ${R}/libusb/libusb)
target_compile_options(cpusb PRIVATE -O2 -w -fvisibility=hidden -pthread -fPIC)

file(GLOB TUNERS ${R}/src/tuner_*.c)
add_library(cprtlsdr STATIC ${R}/src/librtlsdr.c ${TUNERS})
target_include_directories(cprtlsdr PUBLIC ${R}/include)
target_compile_options(cprtlsdr PRIVATE -O2 -w -fPIC)
target_link_libraries(cprtlsdr PUBLIC cpusb)

add_library(carpisdr SHARED ${R}/../carpi_usb.cpp)
target_compile_options(carpisdr PRIVATE -O2)
target_link_libraries(carpisdr cprtlsdr log)
target_link_options(carpisdr PRIVATE -Wl,-z,max-page-size=16384)
