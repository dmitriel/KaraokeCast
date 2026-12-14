cmake_minimum_required(VERSION 3.22.1)
project(karaoke CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

add_library(karaoke SHARED Engine.cpp)
target_compile_options(karaoke PRIVATE -Wall -Wextra -O2 -ffast-math)
target_link_libraries(karaoke oboe::oboe log)
