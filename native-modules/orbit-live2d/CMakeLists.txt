cmake_minimum_required(VERSION 3.22)
project(orbit_live2d LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN YES)

add_library(Live2DCubismCore SHARED IMPORTED)
set_target_properties(Live2DCubismCore PROPERTIES
    IMPORTED_LOCATION "${CORE}/dll/android/${ANDROID_ABI}/libLive2DCubismCore.so"
    INTERFACE_INCLUDE_DIRECTORIES "${CORE}/include")

set(FRAMEWORK_SOURCE OpenGL)
add_subdirectory("${FRAMEWORK}" Framework)
target_compile_definitions(Framework PUBLIC CSM_TARGET_ANDROID_ES2)
target_link_libraries(Framework PUBLIC Live2DCubismCore)

add_library(orbit_live2d SHARED bridge.cpp)
target_link_libraries(orbit_live2d PRIVATE Framework GLESv2 log)
target_link_options(orbit_live2d PRIVATE -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL -s)
