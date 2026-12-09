cmake_minimum_required(VERSION 3.19)
project(miloco_native_inference LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED LLAMA_SRC_DIR)
    message(FATAL_ERROR "LLAMA_SRC_DIR must point to llama.cpp source root")
endif()
if(NOT DEFINED LLAMA_LIB_DIR)
    message(FATAL_ERROR "LLAMA_LIB_DIR must point to prebuilt llama/ggml shared library directory")
endif()

add_library(miloco_native_inference SHARED
    miloco_native_inference.cpp
)

target_include_directories(miloco_native_inference PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${LLAMA_SRC_DIR}/include
    ${LLAMA_SRC_DIR}/ggml/include
    ${LLAMA_SRC_DIR}/tools/mtmd
)

if(NOT ANDROID)
    find_package(JNI REQUIRED)
    target_include_directories(miloco_native_inference PRIVATE ${JNI_INCLUDE_DIRS})
endif()

find_library(LIB_LLAMA llama PATHS ${LLAMA_LIB_DIR} NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)
find_library(LIB_MTMD mtmd PATHS ${LLAMA_LIB_DIR} NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)
find_library(LIB_GGML ggml PATHS ${LLAMA_LIB_DIR} NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)
find_library(LIB_GGML_BASE ggml-base PATHS ${LLAMA_LIB_DIR} NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)

target_link_libraries(miloco_native_inference PRIVATE
    ${LIB_LLAMA}
    ${LIB_MTMD}
    ${LIB_GGML}
    ${LIB_GGML_BASE}
    dl
)

if(ANDROID)
    target_link_libraries(miloco_native_inference PRIVATE log android)
    target_link_options(miloco_native_inference PRIVATE "-Wl,-z,max-page-size=16384")
else()
    target_link_options(miloco_native_inference PRIVATE "-Wl,-rpath,\$ORIGIN")
endif()
