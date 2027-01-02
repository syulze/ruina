# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html

cmake_minimum_required(VERSION 3.18.1)

project("crengine_ng_jni")

set(CMAKE_C_FLAGS_DEBUG     "${CMAKE_C_FLAGS_DEBUG}     -D_DEBUG=1 -DDEBUG=1")
set(CMAKE_CXX_FLAGS_DEBUG   "${CMAKE_CXX_FLAGS_DEBUG}   -D_DEBUG=1 -DDEBUG=1")
set(CMAKE_C_FLAGS_RELEASE   "${CMAKE_C_FLAGS_RELEASE}   -DNDEBUG=1 -O2")
set(CMAKE_CXX_FLAGS_RELEASE "${CMAKE_CXX_FLAGS_RELEASE} -DNDEBUG=1 -O2")

# Set crengine-ng path
if (NOT CRENGINE_NG_COMMON_PREFIX_PATH)
    message(FATAL_ERROR "CRENGINE_NG_COMMON_PREFIX_PATH not defined!")
endif (NOT CRENGINE_NG_COMMON_PREFIX_PATH)

if (NOT ANDROID)
    # For the computer, see tools/engine-build/build-desktop.sh. It has the engine and the libraries in folders of their own.
    set(CRENGINE_NG_ARCH_PREFIX_PATH "${CRENGINE_NG_COMMON_PREFIX_PATH}")
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "arm64-v8a")
    set(CRENGINE_NG_ARCH_PREFIX_PATH "${CRENGINE_NG_COMMON_PREFIX_PATH}/arm64-v8a")
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "armeabi-v7a")
    set(CRENGINE_NG_ARCH_PREFIX_PATH "${CRENGINE_NG_COMMON_PREFIX_PATH}/armeabi-v7a")
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "x86")
    set(CRENGINE_NG_ARCH_PREFIX_PATH "${CRENGINE_NG_COMMON_PREFIX_PATH}/x86")
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "x86_64")
    set(CRENGINE_NG_ARCH_PREFIX_PATH "${CRENGINE_NG_COMMON_PREFIX_PATH}/x86_64")
else ()
    message(FATAL_ERROR "Unsupported ABI=${CMAKE_ANDROID_ARCH_ABI}")
endif ()
if (NOT EXISTS ${CRENGINE_NG_ARCH_PREFIX_PATH})
    message(FATAL_ERROR "${CRENGINE_NG_ARCH_PREFIX_PATH} not exist!")
endif ()
list(APPEND CMAKE_FIND_ROOT_PATH "${CRENGINE_NG_ARCH_PREFIX_PATH}")

get_filename_component(NATIVE_LIBS_DIR "${CRENGINE_NG_COMMON_PREFIX_PATH}/.." ABSOLUTE)
if (NOT ANDROID)
    if (NOT THIRDPARTY_PREFIX)
        message(FATAL_ERROR "THIRDPARTY_PREFIX not defined!")
    endif ()
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "arm64-v8a")
    set(THIRDPARTY_TRIPLET "aarch64-linux-android")
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "armeabi-v7a")
    set(THIRDPARTY_TRIPLET "arm-linux-androideabi")
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "x86")
    set(THIRDPARTY_TRIPLET "i686-linux-android")
elseif ("${CMAKE_ANDROID_ARCH_ABI}" STREQUAL "x86_64")
    set(THIRDPARTY_TRIPLET "x86_64-linux-android")
else ()
    message(FATAL_ERROR "Unsupported ABI=${CMAKE_ANDROID_ARCH_ABI}")
endif ()
if (ANDROID)
    set(THIRDPARTY_PREFIX "${NATIVE_LIBS_DIR}/prefix/${THIRDPARTY_TRIPLET}")
endif ()
if (NOT EXISTS ${THIRDPARTY_PREFIX})
    message(FATAL_ERROR "${THIRDPARTY_PREFIX} not exist!")
endif ()

if (ANDROID)
    find_library(log-lib log)
    find_library(android-lib android)
    set(PLATFORM_LIBS ${log-lib} ${android-lib})
else ()
    # Only the headers: Java is there already when it loads this library. Not find_package(JNI), which also wants a JDK with AWT
    if (NOT EXISTS "${JDK_INCLUDE_DIR}/jni.h")
        message(FATAL_ERROR "JDK_INCLUDE_DIR is not the include folder of a JDK: ${JDK_INCLUDE_DIR}")
    endif ()
    include_directories("${JDK_INCLUDE_DIR}" "${JDK_INCLUDE_DIR}/linux")
    # The engine is built with it, and it changes the layout of its classes
    add_compile_definitions(ANDROID=1)
    list(APPEND CMAKE_PREFIX_PATH "${CRENGINE_NG_ARCH_PREFIX_PATH}" "${THIRDPARTY_PREFIX}")
    # The engine names libwebp only as -lwebp; without this the linker would take the one of the system
    link_directories(BEFORE "${THIRDPARTY_PREFIX}/lib")
endif ()
#set(CMAKE_FIND_DEBUG_MODE ON)
set(CRENGINE_NG_VERSION "0.9.13")
find_package(crengine-ng ${CRENGINE_NG_VERSION} REQUIRED CONFIG)

include_directories(${CRENGINE_NG_INCLUDE_DIR})
include_directories(${THIRDPARTY_PREFIX}/include)

set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -fvisibility=hidden")
set(CMAKE_CXX_FLAGS_RELEASE "${CMAKE_CXX_FLAGS_RELEASE} -flto")
set(CMAKE_CXX_FLAGS_RELWITHDEBINFO "${CMAKE_CXX_FLAGS_RELWITHDEBINFO} -flto")

# Detect poppler availability
set(POPPLER_CORE_LIB "${THIRDPARTY_PREFIX}/lib/libpoppler.a")
set(POPPLER_CPP_LIB "${THIRDPARTY_PREFIX}/lib/libpoppler-cpp.a")
set(ICONV_LIB "${THIRDPARTY_PREFIX}/lib/libiconv.a")
set(CHARSET_LIB "${THIRDPARTY_PREFIX}/lib/libcharset.a")

set(HAVE_POPPLER OFF)
if (EXISTS "${POPPLER_CORE_LIB}" AND EXISTS "${POPPLER_CPP_LIB}" AND EXISTS "${ICONV_LIB}" AND EXISTS "${CHARSET_LIB}")
    set(HAVE_POPPLER ON)
endif ()

set(SRC_LIST
        crengine-ng-jni.cpp
        crengine-ng-binding.cpp
        crlog-jnibridge.cpp
        platform.cpp
        crjnienv.cpp
        bookinput.cpp
        epubdetails.cpp
        smallcover.cpp
        lvtocitem-binding.cpp
        jnigraphicslib.cpp
        lvcolordrawbufex.cpp
        lvdocview_wrapper.cpp
        lvdocview_wrapper_private.cpp
        lvdocviewcallback-jnibridge.cpp
        hyphdataloaderproxy.cpp
)

if (HAVE_POPPLER)
    list(APPEND SRC_LIST lvpdfview.cpp lvpdfview_wrapper_private.cpp)
endif ()

add_library(crengine_ng_jni SHARED ${SRC_LIST})

if (HAVE_POPPLER)
    target_compile_definitions(crengine_ng_jni PRIVATE CR_HAS_POPPLER=1)
endif ()

target_link_libraries(crengine_ng_jni
        ${PLATFORM_LIBS}
        crengine-ng::crengine-ng_static
)

if (NOT ANDROID)
    target_link_libraries(crengine_ng_jni ${THIRDPARTY_PREFIX}/lib/libsharpyuv.a)
    # The library lives in one process with Java, Skia and Fontconfig, which bring other versions of the same libraries.
    # So nothing of ours is to be seen from outside. build-desktop.sh reads the map to find what came from the system.
    target_link_options(crengine_ng_jni PRIVATE
            -static-libgcc -static-libstdc++
            -Wl,--exclude-libs,ALL -Wl,-Bsymbolic -Wl,--no-undefined -Wl,-z,relro
            -Wl,-Map=${CMAKE_CURRENT_BINARY_DIR}/crengine_ng_jni.map)
elseif (CMAKE_BUILD_TYPE STREQUAL "Release")
    # Up to 30 MB, depending on how the libraries were built. The names of functions stay, for reports of crashes
    target_link_options(crengine_ng_jni PRIVATE -Wl,--strip-debug)
endif ()

if (HAVE_POPPLER)
    target_link_libraries(crengine_ng_jni
            ${POPPLER_CPP_LIB}
            ${POPPLER_CORE_LIB}
            ${ICONV_LIB}
            ${CHARSET_LIB}
    )
endif ()
