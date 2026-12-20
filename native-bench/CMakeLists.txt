cmake_minimum_required(VERSION 3.16)
project(libime_t9_bench LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(LibIMECore REQUIRED CONFIG)
find_package(LibIMEPinyin REQUIRED CONFIG)
find_package(Fcitx5Utils REQUIRED CONFIG)

add_executable(libime_bench libime_bench.cpp)
target_link_libraries(libime_bench PRIVATE
    LibIME::Core
    LibIME::Pinyin
    Fcitx5::Utils
)

add_executable(test_t9 test_t9.cpp)
target_link_libraries(test_t9 PRIVATE
    LibIME::Core
    LibIME::Pinyin
    Fcitx5::Utils
)

add_executable(diag_t9 diag_t9.cpp)
target_link_libraries(diag_t9 PRIVATE
    LibIME::Core
    LibIME::Pinyin
    Fcitx5::Utils
)
