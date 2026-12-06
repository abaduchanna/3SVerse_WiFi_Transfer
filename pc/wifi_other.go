//go:build !windows

package main

func wifiBand() string { return "" }

func preferFiveGHz() {}
