cmake_minimum_required(VERSION 3.22)
project(openbridge_camera_loopback LANGUAGES CXX)
find_package(JNI REQUIRED)
get_filename_component(ROOT "${CMAKE_CURRENT_LIST_DIR}/../../.." ABSOLUTE)
add_library(prooftray SHARED
    "${ROOT}/app/src/main/cpp/ptp_jni.cc"
    "${ROOT}/core/src/ptp.cc"
    "${ROOT}/core/src/nikon_pairing.cc"
    "${ROOT}/core/src/nikon_location.cc"
    "${ROOT}/third_party/furble/Blowfish.cpp")
target_compile_features(prooftray PRIVATE cxx_std_20)
target_include_directories(prooftray PRIVATE ${JNI_INCLUDE_DIRS} "${ROOT}/core/include" "${ROOT}/third_party/furble")
if(MINGW)
    set_target_properties(prooftray PROPERTIES PREFIX "")
    target_link_options(prooftray PRIVATE -static -static-libstdc++ -static-libgcc)
endif()
