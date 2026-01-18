package main

const (
	ServerPort       = 8743
	ServerPortHTTPS  = 8744
	PhotosDir        = "./photos"
	DatabasePath     = "./photosync.db"
	DevicesPath      = "./devices.json"
	ApiKeyFile       = "./api_key.txt"
	CertFile         = "./cert.pem"
	KeyFile          = "./key.pem"
	MaxFileSizeMB    = 500
	DaysBeforeDelete = 14
	RateLimitPerMin  = 100
	Version          = "2.0.0"
)

var AllowedExtensions = []string{
	".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic",
	".mp4", ".mov", ".avi", ".mkv", ".3gp",
}
