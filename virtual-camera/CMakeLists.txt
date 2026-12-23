cmake_minimum_required(VERSION 3.20)
project(GendevVirtualCamera LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(WIN32)
  add_library(GendevVirtualCamera SHARED
    GendevVirtualCamera.cpp
    GendevVirtualCamera.def
  )
  target_link_libraries(GendevVirtualCamera PRIVATE
    mfplat
    mfuuid
    ole32
    oleaut32
  )
  target_compile_definitions(GendevVirtualCamera PRIVATE UNICODE _UNICODE WIN32_LEAN_AND_MEAN)
else()
  message(STATUS "GendevVirtualCamera builds on Windows.")
endif()
