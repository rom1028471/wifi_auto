package main

import (
	"encoding/json"
	"log"
	"os"
	"strings"
	"sync"
	"time"
)

type Database struct {
	path  string
	data  DatabaseData
	mutex sync.RWMutex
}

type DatabaseData struct {
	Files []FileRecord `json:"files"`
}

type FileRecord struct {
	ID               int64     `json:"id"`
	DeviceID         string    `json:"device_id"`
	FileHash         string    `json:"file_hash"`
	OriginalFilename string    `json:"original_filename"`
	ServerPath       string    `json:"server_path"`
	FileSize         int64     `json:"file_size"`
	MediaType        string    `json:"media_type"`
	CreatedAt        time.Time `json:"created_at"`
	UploadedAt       time.Time `json:"uploaded_at"`
}

func NewDatabase(path string) (*Database, error) {
	db := &Database{
		path: path,
		data: DatabaseData{Files: []FileRecord{}},
	}

	if _, err := os.Stat(path); err == nil {
		file, err := os.ReadFile(path)
		if err != nil {
			return nil, err
		}
		if len(file) > 0 {
			if err := json.Unmarshal(file, &db.data); err != nil {
				return nil, err
			}
		}
	}

	log.Println("Database initialized")
	return db, nil
}

func (d *Database) save() error {
	data, err := json.MarshalIndent(d.data, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(d.path, data, 0644)
}

func (d *Database) InsertFile(record *FileRecord) error {
	d.mutex.Lock()
	defer d.mutex.Unlock()

	maxID := int64(0)
	for _, f := range d.data.Files {
		if f.ID > maxID {
			maxID = f.ID
		}
	}
	record.ID = maxID + 1
	record.UploadedAt = time.Now()

	d.data.Files = append(d.data.Files, *record)
	return d.save()
}

func (d *Database) FileExistsByHash(hash string) (bool, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	for _, f := range d.data.Files {
		if f.FileHash == hash {
			return true, nil
		}
	}
	return false, nil
}

func (d *Database) FileExistsByHashAndDevice(hash string, deviceID string) (bool, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	for _, f := range d.data.Files {
		if f.FileHash == hash && f.DeviceID == deviceID {
			return true, nil
		}
	}
	return false, nil
}

func (d *Database) GetFileByHash(hash string) (*FileRecord, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	for _, f := range d.data.Files {
		if f.FileHash == hash {
			return &f, nil
		}
	}
	return nil, nil
}

func (d *Database) GetMissingHashes(hashes []string) ([]string, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	existingHashes := make(map[string]bool)
	for _, f := range d.data.Files {
		existingHashes[f.FileHash] = true
	}

	missing := make([]string, 0)
	for _, h := range hashes {
		if !existingHashes[h] {
			missing = append(missing, h)
		}
	}
	return missing, nil
}

func (d *Database) GetMissingHashesForDevice(hashes []string, deviceID string) ([]string, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	// Для конкретного устройства проверяем его файлы
	existingHashes := make(map[string]bool)
	for _, f := range d.data.Files {
		if f.DeviceID == deviceID || f.DeviceID == "" {
			existingHashes[f.FileHash] = true
		}
	}

	missing := make([]string, 0)
	for _, h := range hashes {
		if !existingHashes[h] {
			missing = append(missing, h)
		}
	}
	return missing, nil
}

func (d *Database) GetDeletableHashes(hashes []string, daysThreshold int) ([]string, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	threshold := time.Now().AddDate(0, 0, -daysThreshold)
	hashSet := make(map[string]bool)
	for _, h := range hashes {
		hashSet[h] = true
	}

	deletable := make([]string, 0)
	for _, f := range d.data.Files {
		if hashSet[f.FileHash] && f.UploadedAt.Before(threshold) {
			deletable = append(deletable, f.FileHash)
		}
	}
	return deletable, nil
}

func (d *Database) GetDeletableHashesForDevice(hashes []string, daysThreshold int, deviceID string) ([]string, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	threshold := time.Now().AddDate(0, 0, -daysThreshold)
	hashSet := make(map[string]bool)
	for _, h := range hashes {
		hashSet[h] = true
	}

	deletable := make([]string, 0)
	for _, f := range d.data.Files {
		if (f.DeviceID == deviceID || f.DeviceID == "") && hashSet[f.FileHash] && f.UploadedAt.Before(threshold) {
			deletable = append(deletable, f.FileHash)
		}
	}
	return deletable, nil
}

func (d *Database) GetStatsForDevice(deviceID string) (*StatsResponse, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	stats := &StatsResponse{
		TotalFiles: 0,
	}

	var totalSize int64
	var oldestTime, newestTime time.Time
	first := true

	for _, f := range d.data.Files {
		if deviceID != "" && f.DeviceID != deviceID && f.DeviceID != "" {
			continue
		}

		stats.TotalFiles++
		totalSize += f.FileSize

		if strings.HasPrefix(f.MediaType, "image/") {
			stats.PhotoCount++
		} else if strings.HasPrefix(f.MediaType, "video/") {
			stats.VideoCount++
		}

		if first {
			oldestTime = f.CreatedAt
			newestTime = f.CreatedAt
			first = false
		} else {
			if f.CreatedAt.Before(oldestTime) {
				oldestTime = f.CreatedAt
			}
			if f.CreatedAt.After(newestTime) {
				newestTime = f.CreatedAt
			}
		}
	}

	stats.TotalSizeMB = totalSize / (1024 * 1024)
	if !first {
		stats.OldestFileAt = oldestTime.Format("2006-01-02")
		stats.NewestFileAt = newestTime.Format("2006-01-02")
	}

	return stats, nil
}

func (d *Database) GetStats() (*StatsResponse, error) {
	d.mutex.RLock()
	defer d.mutex.RUnlock()

	stats := &StatsResponse{
		TotalFiles: len(d.data.Files),
	}

	if len(d.data.Files) == 0 {
		return stats, nil
	}

	var totalSize int64
	var oldestTime, newestTime time.Time
	oldestTime = d.data.Files[0].CreatedAt
	newestTime = d.data.Files[0].CreatedAt

	for _, f := range d.data.Files {
		totalSize += f.FileSize

		if strings.HasPrefix(f.MediaType, "image/") {
			stats.PhotoCount++
		} else if strings.HasPrefix(f.MediaType, "video/") {
			stats.VideoCount++
		}

		if f.CreatedAt.Before(oldestTime) {
			oldestTime = f.CreatedAt
		}
		if f.CreatedAt.After(newestTime) {
			newestTime = f.CreatedAt
		}
	}

	stats.TotalSizeMB = totalSize / (1024 * 1024)
	stats.OldestFileAt = oldestTime.Format("2006-01-02")
	stats.NewestFileAt = newestTime.Format("2006-01-02")

	return stats, nil
}

func (d *Database) Close() error {
	return nil
}

// CleanupMissingFiles удаляет из базы записи о файлах,
// которые были удалены вручную с диска
func (d *Database) CleanupMissingFiles() (int, error) {
	d.mutex.Lock()
	defer d.mutex.Unlock()

	validFiles := make([]FileRecord, 0, len(d.data.Files))
	removed := 0

	for _, f := range d.data.Files {
		// Проверяем существует ли файл на диске
		if _, err := os.Stat(f.ServerPath); err == nil {
			validFiles = append(validFiles, f)
		} else if os.IsNotExist(err) {
			log.Printf("Removing orphaned record: %s (file not found: %s)", f.OriginalFilename, f.ServerPath)
			removed++
		} else {
			// Другая ошибка - сохраняем запись
			validFiles = append(validFiles, f)
		}
	}

	if removed > 0 {
		d.data.Files = validFiles
		if err := d.save(); err != nil {
			return 0, err
		}
		log.Printf("Cleaned up %d orphaned records", removed)
	}

	return removed, nil
}
