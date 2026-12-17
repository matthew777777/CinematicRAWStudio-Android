# SPDX-License-Identifier: GPL-3.0-or-later
# libjpeg-turbo and libjxl for photo export, at the versions RawLens uses.
# Offline builds: -DCRS_LIBJXL_SOURCE=<checkout of v0.13.0 with brotli, highway and skcms>.
include(FetchContent)
include(ExternalProject)
FetchContent_Declare(libjpeg_turbo_source
    URL https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.2.0/libjpeg-turbo-3.2.0.tar.gz
    URL_HASH SHA256=6f30092cef9fb839779646608f4ee14ae3cbac989c47fa05e841b0841f09878e)
FetchContent_GetProperties(libjpeg_turbo_source)
if(NOT libjpeg_turbo_source_POPULATED)
    FetchContent_Populate(libjpeg_turbo_source)
endif()
set(CRS_JPEG_BUILD ${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo)
file(MAKE_DIRECTORY ${CRS_JPEG_BUILD})
# libjpeg-turbo refuses add_subdirectory.
ExternalProject_Add(libjpeg_turbo_external
    SOURCE_DIR ${libjpeg_turbo_source_SOURCE_DIR}
    BINARY_DIR ${CRS_JPEG_BUILD}
    DOWNLOAD_COMMAND "" UPDATE_COMMAND "" PATCH_COMMAND "" INSTALL_COMMAND ""
    CMAKE_GENERATOR ${CMAKE_GENERATOR}
    CMAKE_ARGS -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE} -DANDROID_ABI=${ANDROID_ABI} -DANDROID_PLATFORM=${ANDROID_PLATFORM}
        -DANDROID_NDK=${ANDROID_NDK} -DCMAKE_BUILD_TYPE=Release -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DWITH_TURBOJPEG=OFF -DWITH_TOOLS=OFF -DWITH_TESTS=OFF -DWITH_SIMD=ON
    BUILD_COMMAND ${CMAKE_COMMAND} --build <BINARY_DIR> --target jpeg-static
    BUILD_BYPRODUCTS ${CRS_JPEG_BUILD}/libjpeg.a)
add_library(crs_jpeg STATIC IMPORTED GLOBAL)
set_target_properties(crs_jpeg PROPERTIES IMPORTED_LOCATION ${CRS_JPEG_BUILD}/libjpeg.a
    INTERFACE_INCLUDE_DIRECTORIES "${libjpeg_turbo_source_SOURCE_DIR}/src;${CRS_JPEG_BUILD}")
add_dependencies(crs_jpeg libjpeg_turbo_external)

set(CRS_LIBJXL_SOURCE "" CACHE PATH "libjxl v0.13.0 checkout to use instead of downloading it")
if(CRS_LIBJXL_SOURCE STREQUAL "")
    # One checkout for every ABI and build type, which Gradle configures in parallel.
    get_filename_component(CRS_DEPS ${CMAKE_CURRENT_SOURCE_DIR}/../../../.cxx/deps ABSOLUTE)
    set(CRS_LIBJXL_SOURCE ${CRS_DEPS}/libjxl-0.13.0)
    file(MAKE_DIRECTORY ${CRS_DEPS})
    file(LOCK ${CRS_DEPS}/libjxl.lock TIMEOUT 1200)
    if(NOT EXISTS ${CRS_LIBJXL_SOURCE}/.complete)
        find_package(Git REQUIRED)
        file(REMOVE_RECURSE ${CRS_LIBJXL_SOURCE})
        execute_process(COMMAND ${GIT_EXECUTABLE} clone -q --branch v0.13.0 --depth 1 https://github.com/libjxl/libjxl.git ${CRS_LIBJXL_SOURCE} RESULT_VARIABLE failed)
        if(failed)
            message(FATAL_ERROR "Cannot download libjxl. Set CRS_LIBJXL_SOURCE to build offline.")
        endif()
        execute_process(COMMAND ${GIT_EXECUTABLE} rev-parse HEAD WORKING_DIRECTORY ${CRS_LIBJXL_SOURCE} OUTPUT_VARIABLE revision OUTPUT_STRIP_TRAILING_WHITESPACE)
        if(NOT revision STREQUAL "5a7da83447212fe4900fc29ce97430b881caa67e")
            message(FATAL_ERROR "Unexpected libjxl revision ${revision}")
        endif()
        execute_process(COMMAND ${GIT_EXECUTABLE} submodule update -q --init --depth 1 third_party/brotli third_party/highway third_party/skcms
            WORKING_DIRECTORY ${CRS_LIBJXL_SOURCE} RESULT_VARIABLE failed)
        if(failed)
            message(FATAL_ERROR "Cannot download libjxl's submodules")
        endif()
        file(TOUCH ${CRS_LIBJXL_SOURCE}/.complete)
    endif()
    file(LOCK ${CRS_DEPS}/libjxl.lock RELEASE)
endif()
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
foreach(part TOOLS EXAMPLES BENCHMARK FUZZERS DOXYGEN MANPAGES VIEWERS PLUGINS DEVTOOLS SJPEG JPEGLI)
    set(JPEGXL_ENABLE_${part} OFF CACHE BOOL "" FORCE)
endforeach()
set(JPEGXL_ENABLE_SKCMS ON CACHE BOOL "" FORCE)
add_subdirectory(${CRS_LIBJXL_SOURCE} libjxl EXCLUDE_FROM_ALL)
