package main

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"
)

type Storage struct {
	basePath string
}

func NewStorage(basePath string) (*Storage, error) {
	if err := os.MkdirAll(basePath, 0755); err != nil {
		return nil, fmt.Errorf("failed to create storage directory: %w", err)
	}

	return &Storage{basePath: basePath}, nil
}

func (s *Storage) SaveFile(data io.Reader, hash string, originalFilename string, createdAt time.Time) (string, int64, error) {
	ext := strings.ToLower(filepath.Ext(originalFilename))
	if ext == "" {
		ext = ".jpg"
	}

	if !isAllowedExtension(ext) {
		return "", 0, fmt.Errorf("file extension not allowed: %s", ext)
	}

	year := createdAt.Format("2006")
	month := createdAt.Format("01")
	dateTime := createdAt.Format("20060102_150405")
	shortHash := hash[:8]

	dirPath := filepath.Join(s.basePath, year, month)
	if err := os.MkdirAll(dirPath, 0755); err != nil {
		return "", 0, fmt.Errorf("failed to create directory: %w", err)
	}

	filename := fmt.Sprintf("%s_%s%s", dateTime, shortHash, ext)
	fullPath := filepath.Join(dirPath, filename)

	tempPath := fullPath + ".tmp"
	file, err := os.Create(tempPath)
	if err != nil {
		return "", 0, fmt.Errorf("failed to create file: %w", err)
	}

	hasher := sha256.New()
	multiWriter := io.MultiWriter(file, hasher)

	size, err := io.Copy(multiWriter, data)
	if err != nil {
		file.Close()
		os.Remove(tempPath)
		return "", 0, fmt.Errorf("failed to write file: %w", err)
	}

	if err := file.Close(); err != nil {
		os.Remove(tempPath)
		return "", 0, fmt.Errorf("failed to close file: %w", err)
	}

	calculatedHash := hex.EncodeToString(hasher.Sum(nil))
	if calculatedHash != hash {
		os.Remove(tempPath)
		return "", 0, fmt.Errorf("hash mismatch: expected %s, got %s", hash, calculatedHash)
	}

	if err := os.Rename(tempPath, fullPath); err != nil {
		os.Remove(tempPath)
		return "", 0, fmt.Errorf("failed to rename file: %w", err)
	}

	relativePath := filepath.Join(year, month, filename)
	relativePath = strings.ReplaceAll(relativePath, "\\", "/")

	return relativePath, size, nil
}

// SaveFileNoHashCheck сохраняет файл без проверки хеша содержимого.
// Используется когда файл может быть сжат и хеш содержимого отличается от original_hash.
// original_hash используется только для именования файла.
// deviceId используется для разделения папок по устройствам.
func (s *Storage) SaveFileNoHashCheck(data io.Reader, originalHash string, originalFilename string, createdAt time.Time, deviceId string) (string, int64, error) {
	ext := strings.ToLower(filepath.Ext(originalFilename))
	if ext == "" {
		ext = ".jpg"
	}

	if !isAllowedExtension(ext) {
		return "", 0, fmt.Errorf("file extension not allowed: %s", ext)
	}

	year := createdAt.Format("2006")
	month := createdAt.Format("01")
	dateTime := createdAt.Format("20060102_150405")
	shortHash := originalHash[:8]

	// Используем короткий deviceId (первые 8 символов) для имени папки
	shortDeviceId := deviceId
	if len(shortDeviceId) > 8 {
		shortDeviceId = shortDeviceId[:8]
	}
	if shortDeviceId == "" {
		shortDeviceId = "unknown"
	}

	// Структура: photos/device_id/year/month/file
	dirPath := filepath.Join(s.basePath, shortDeviceId, year, month)
	if err := os.MkdirAll(dirPath, 0755); err != nil {
		return "", 0, fmt.Errorf("failed to create directory: %w", err)
	}

	filename := fmt.Sprintf("%s_%s%s", dateTime, shortHash, ext)
	fullPath := filepath.Join(dirPath, filename)

	// Проверяем не существует ли уже файл с таким именем
	if _, err := os.Stat(fullPath); err == nil {
		// Файл уже существует — добавляем суффикс
		for i := 1; i < 100; i++ {
			filename = fmt.Sprintf("%s_%s_%d%s", dateTime, shortHash, i, ext)
			fullPath = filepath.Join(dirPath, filename)
			if _, err := os.Stat(fullPath); os.IsNotExist(err) {
				break
			}
		}
	}

	tempPath := fullPath + ".tmp"
	file, err := os.Create(tempPath)
	if err != nil {
		return "", 0, fmt.Errorf("failed to create file: %w", err)
	}

	size, err := io.Copy(file, data)
	if err != nil {
		file.Close()
		os.Remove(tempPath)
		return "", 0, fmt.Errorf("failed to write file: %w", err)
	}

	if err := file.Close(); err != nil {
		os.Remove(tempPath)
		return "", 0, fmt.Errorf("failed to close file: %w", err)
	}

	if err := os.Rename(tempPath, fullPath); err != nil {
		os.Remove(tempPath)
		return "", 0, fmt.Errorf("failed to rename file: %w", err)
	}

	relativePath := filepath.Join(shortDeviceId, year, month, filename)
	relativePath = strings.ReplaceAll(relativePath, "\\", "/")

	return relativePath, size, nil
}

func (s *Storage) FileExists(relativePath string) bool {
	fullPath := filepath.Join(s.basePath, relativePath)
	_, err := os.Stat(fullPath)
	return err == nil
}

func (s *Storage) GetFullPath(relativePath string) string {
	return filepath.Join(s.basePath, relativePath)
}

func isAllowedExtension(ext string) bool {
	ext = strings.ToLower(ext)
	for _, allowed := range AllowedExtensions {
		if ext == allowed {
			return true
		}
	}
	return false
}

func sanitizeFilename(filename string) string {
	filename = filepath.Base(filename)
	filename = strings.ReplaceAll(filename, "..", "")
	filename = strings.ReplaceAll(filename, "/", "")
	filename = strings.ReplaceAll(filename, "\\", "")

	if filename == "" || filename == "." {
		filename = "file"
	}

	return filename
}
