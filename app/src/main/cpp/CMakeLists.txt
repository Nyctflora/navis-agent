cmake_minimum_required(VERSION 3.22.1)
project("navis_edge" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(navis_edge SHARED
    navis_edge_jni.cpp
)

target_compile_options(navis_edge PRIVATE
    -O3
    -ffast-math
    -fvisibility=hidden
    -Wall
    -Wextra
)

# 按 16 KB 对齐动态库的可加载段，兼容大页设备。
target_link_options(navis_edge PRIVATE
    "-Wl,-z,max-page-size=16384"
)

find_library(log-lib log)
find_library(z-lib z)

target_link_libraries(navis_edge
    ${log-lib}
    ${z-lib}
)
