idf_component_register(
    SRCS main.c rec.c store.c console.c hooks.c pmu.cpp proto.c twrtc.c haptic.c display.c ui.c blexfer.c
    INCLUDE_DIRS .
    REQUIRES XPowersLib esp_driver_i2c esp_driver_i2s esp_driver_gpio esp_driver_usb_serial_jtag
             esp_partition nvs_flash esp_timer esp_hw_support esp_system driver freertos log
             bt esp_lcd esp_driver_spi esp_driver_ledc heap)
