cmake_minimum_required(VERSION 3.22.1)
project(tamadroid C)

# Оригинальная TamaLIB (jcrona) без изменений. Если папки нет — скачивается с GitHub.
set(TAMALIB_DIR ${CMAKE_CURRENT_SOURCE_DIR}/tamalib)
if(NOT EXISTS ${TAMALIB_DIR}/tamalib.c)
    include(FetchContent)
    FetchContent_Declare(tamalib
        GIT_REPOSITORY https://github.com/jcrona/tamalib.git
        GIT_TAG master
        SOURCE_DIR ${TAMALIB_DIR})
    FetchContent_Populate(tamalib)
endif()

file(GLOB TAMALIB_SRC ${TAMALIB_DIR}/*.c)
add_library(tamadroid SHARED tama_jni.c ${TAMALIB_SRC})
# hal_types.h лежит здесь: TamaLIB ищет его как "../hal_types.h"
target_include_directories(tamadroid PRIVATE ${CMAKE_CURRENT_SOURCE_DIR} ${TAMALIB_DIR})
target_link_libraries(tamadroid log)
