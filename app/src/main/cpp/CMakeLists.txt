cmake_minimum_required(VERSION 3.22.1)
project(browserjit LANGUAGES CXX)

add_library(browserjit SHARED browser_jit.cpp)
target_compile_features(browserjit PRIVATE cxx_std_17)
target_compile_options(browserjit PRIVATE -O2 -fvisibility=hidden -Wall -Wextra)
