package socket

import (
	"os"

	"github.com/go-gost/x/config"
)

func saveConfig() {

	file := "gost.json"

	f, err := os.OpenFile(file, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0600)
	if err != nil {
		return
	}
	defer f.Close()
	_ = os.Chmod(file, 0600)

	if err := config.Global().Write(f, "json"); err != nil {

		return
	}

	return
}
