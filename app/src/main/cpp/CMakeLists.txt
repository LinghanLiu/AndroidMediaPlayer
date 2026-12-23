cmake_minimum_required(VERSION 3.22)
project(amp_bufferid C)
add_library(amp_bufferid SHARED buffer_id.c)
target_link_libraries(amp_bufferid android)

add_library(amp_downscale_probe SHARED downscale_probe.c)
target_link_libraries(amp_downscale_probe android dl)
