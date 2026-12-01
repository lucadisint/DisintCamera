cmake_minimum_required(VERSION 3.18)
project(disint_hdr LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)

add_library(disint_hdr SHARED disint_hdr.cpp raw_hdr.cpp)

if (ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(disint_hdr PRIVATE -O3 -ffast-math -march=armv8.2-a+fp16+dotprod)
else()
    target_compile_options(disint_hdr PRIVATE -O3 -ffast-math)
endif()

target_link_options(disint_hdr PRIVATE -Wl,-z,max-page-size=16384)

find_library(LOG_LIB log)
find_library(JNIGRAPHICS_LIB jnigraphics)
target_link_libraries(disint_hdr PRIVATE ${LOG_LIB} ${JNIGRAPHICS_LIB})
