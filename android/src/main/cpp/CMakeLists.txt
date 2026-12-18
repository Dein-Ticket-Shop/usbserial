cmake_minimum_required(VERSION 3.10)
project(usbserial_reset C)
add_library(usbserial_reset SHARED usb_reset.c)
