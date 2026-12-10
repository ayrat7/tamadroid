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

# Поля state_t отличаются между версиями TamaLIB — определяем, какие есть,
# и генерируем tama_fields.h для сохранений. Сама TamaLIB не меняется.
include(CheckCSourceCompiles)
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)
set(CMAKE_REQUIRED_INCLUDES ${CMAKE_CURRENT_SOURCE_DIR} ${TAMALIB_DIR})
set(OPT_FIELDS "")
foreach(F IN ITEMS
        clk_timer_timestamp
        clk_timer_2hz_timestamp clk_timer_4hz_timestamp clk_timer_8hz_timestamp
        clk_timer_16hz_timestamp clk_timer_32hz_timestamp clk_timer_64hz_timestamp
        clk_timer_128hz_timestamp clk_timer_256hz_timestamp
        prog_timer_timestamp prog_timer_enabled prog_timer_data prog_timer_rld
        call_depth cpu_halted)
    unset(HAS_${F} CACHE)
    check_c_source_compiles("#include \"cpu.h\"
int probe(void) { state_t s; return (int)sizeof(*s.${F}); }" HAS_${F})
    if(HAS_${F})
        string(APPEND OPT_FIELDS " X(${F})")
    endif()
endforeach()
message(STATUS "TamaDroid: optional state fields:${OPT_FIELDS}")
file(READ ${TAMALIB_DIR}/cpu.h CPU_H)
string(REGEX MATCH "typedef struct {[^}]*} state_t;" STATE_T "${CPU_H}")
message(STATUS "TamaLIB state_t:\n${STATE_T}")
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/tama_fields.h "#define TAMA_OPT_FIELDS(X)${OPT_FIELDS}\n")
target_include_directories(tamadroid PRIVATE ${CMAKE_CURRENT_BINARY_DIR})

include(CheckCSourceCompiles)
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)
set(CMAKE_REQUIRED_INCLUDES ${CMAKE_CURRENT_SOURCE_DIR} ${TAMALIB_DIR})
set(OPT_FIELDS "")
foreach(F IN ITEMS clk_timer_timestamp clk_timer_2hz_timestamp clk_timer_4hz_timestamp
        clk_timer_8hz_timestamp clk_timer_16hz_timestamp clk_timer_32hz_timestamp
        clk_timer_64hz_timestamp clk_timer_128hz_timestamp clk_timer_256hz_timestamp
        prog_timer_timestamp prog_timer_enabled prog_timer_data prog_timer_rld
        call_depth cpu_halted)
    unset(HAS_${F} CACHE)
    check_c_source_compiles("#include \"cpu.h\"
int probe(void) { state_t s; return (int)sizeof(*s.${F}); }" HAS_${F})
    if(HAS_${F})
        string(APPEND OPT_FIELDS " X(${F})")
    endif()
endforeach()
message(STATUS "TamaDroid fields:${OPT_FIELDS}")
file(READ ${TAMALIB_DIR}/cpu.h CPU_H)
string(REGEX MATCH "typedef struct {[^}]*} state_t;" STATE_T "${CPU_H}")
message(STATUS "TamaLIB state_t:\n${STATE_T}")
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/tama_fields.h "#define TAMA_OPT_FIELDS(X)${OPT_FIELDS}\n")
target_include_directories(tamadroid PRIVATE ${CMAKE_CURRENT_BINARY_DIR})
