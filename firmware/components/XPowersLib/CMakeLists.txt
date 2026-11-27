# Trimmed copy of lewisxhe/XPowersLib for ESP-IDF (AXP2101 only is used by this project).
# Added REQUIRES: the upstream file relied on implicit component deps.
set(src_dirs ./src)
set(include_dirs ./src
                ./src/REG)
idf_component_register(SRC_DIRS ${src_dirs}
                       INCLUDE_DIRS ${include_dirs}
                       REQUIRES esp_driver_i2c esp_driver_gpio log)
