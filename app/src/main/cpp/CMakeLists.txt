cmake_minimum_required(VERSION 3.22)
project(island_flight LANGUAGES CXX)

find_package(lsplt REQUIRED CONFIG)
add_library(island_flight SHARED
    native_entry.cpp
    lsposed_hook_backend.cpp
    launcher_gate.cpp
    frame_hook.cpp
    app_blur.cpp
    genie_renderer.cpp
    flight.cpp
    motion.cpp
    open_motion.cpp
    open_diagnostics.cpp
)
target_compile_features(island_flight PRIVATE cxx_std_17)
target_compile_options(island_flight PRIVATE
    -fno-exceptions -fno-rtti -fvisibility=hidden -fvisibility-inlines-hidden
    -ffunction-sections -fdata-sections -mbranch-protection=standard
    -Wall -Wextra -Werror
)
target_link_options(island_flight PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
    -Wl,--gc-sections -Wl,--no-undefined -Wl,-z,relro -Wl,-z,now
    "-Wl,-rpath,$ORIGIN"
)
target_link_libraries(island_flight PRIVATE log dl binder_ndk lsplt::lsplt)
