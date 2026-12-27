# SPDX-License-Identifier: BSL-1.0

if(XRT_BUILD_CV10_SPATIAL_LAUNCHER)
	find_package(OpenXR CONFIG REQUIRED)
	add_library(cv10-spatial-launcher SHARED cv10_spatial_launcher.cpp cv10_launcher_models.cpp)
	target_compile_features(cv10-spatial-launcher PRIVATE cxx_std_17)
	target_include_directories(cv10-spatial-launcher SYSTEM PRIVATE ${PROJECT_SOURCE_DIR}/src/external/cgltf)
	target_link_libraries(cv10-spatial-launcher PRIVATE xrt-interfaces OpenXR::openxr_loader EGL GLESv3 android dl jnigraphics log mediandk)
endif()

add_library(cv10-kit-slam SHARED cv10_kit_slam.cpp)
target_compile_features(cv10-kit-slam PRIVATE cxx_std_17)
target_link_libraries(cv10-kit-slam PRIVATE dl)
target_link_options(cv10-kit-slam PRIVATE -Wl,-z,max-page-size=16384)

if(XRT_MODULE_MERCURY_HANDTRACKING AND TARGET t_ht_mercury)
	add_library(mercury_hand_jni SHARED mercury_hand_jni.cpp mercury_hand_pipeline.cpp mercury_hand_pipeline.hpp)
	target_compile_features(mercury_hand_jni PRIVATE cxx_std_17)
	target_link_libraries(mercury_hand_jni PRIVATE t_ht_mercury aux-includes xrt-interfaces aux_os aux_util aux_math aux_tracking log)
	# Debug info for the statically linked Mercury/kine_lm templates is ~52 MB
	# (APK weight ~10 MB even after deflate); keep code symbols but drop DWARF.
	target_link_options(mercury_hand_jni PRIVATE -Wl,-z,max-page-size=16384 -Wl,--strip-debug)
endif()
