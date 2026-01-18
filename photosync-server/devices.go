package main

import (
	"encoding/json"
	"log"
	"os"
	"sync"
	"time"
)

type DeviceManager struct {
	path    string
	data    DevicesData
	mutex   sync.RWMutex
}

type DevicesData struct {
	Devices []Device `json:"devices"`
}

type Device struct {
	ID           string    `json:"id"`
	Name         string    `json:"name"`
	Model        string    `json:"model"`
	Manufacturer string    `json:"manufacturer"`
	AndroidVersion string  `json:"android_version"`
	AppVersion   string    `json:"app_version"`
	RegisteredAt time.Time `json:"registered_at"`
	LastSeenAt   time.Time `json:"last_seen_at"`
	FilesCount   int       `json:"files_count"`
	TotalSizeMB  int64     `json:"total_size_mb"`
}

func NewDeviceManager(path string) (*DeviceManager, error) {
	dm := &DeviceManager{
		path: path,
		data: DevicesData{Devices: []Device{}},
	}

	if _, err := os.Stat(path); err == nil {
		file, err := os.ReadFile(path)
		if err != nil {
			return nil, err
		}
		if len(file) > 0 {
			if err := json.Unmarshal(file, &dm.data); err != nil {
				return nil, err
			}
		}
	}

	log.Printf("Device manager initialized with %d devices", len(dm.data.Devices))
	return dm, nil
}

func (dm *DeviceManager) save() error {
	data, err := json.MarshalIndent(dm.data, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(dm.path, data, 0644)
}

func (dm *DeviceManager) RegisterDevice(device *Device) error {
	dm.mutex.Lock()
	defer dm.mutex.Unlock()

	// Проверяем, существует ли устройство
	for i, d := range dm.data.Devices {
		if d.ID == device.ID {
			// Обновляем существующее устройство
			dm.data.Devices[i].Name = device.Name
			dm.data.Devices[i].Model = device.Model
			dm.data.Devices[i].Manufacturer = device.Manufacturer
			dm.data.Devices[i].AndroidVersion = device.AndroidVersion
			dm.data.Devices[i].AppVersion = device.AppVersion
			dm.data.Devices[i].LastSeenAt = time.Now()
			log.Printf("Device updated: %s (%s)", device.Name, device.ID)
			return dm.save()
		}
	}

	// Регистрируем новое устройство
	device.RegisteredAt = time.Now()
	device.LastSeenAt = time.Now()
	dm.data.Devices = append(dm.data.Devices, *device)
	log.Printf("New device registered: %s (%s)", device.Name, device.ID)
	return dm.save()
}

func (dm *DeviceManager) UpdateLastSeen(deviceID string) {
	dm.mutex.Lock()
	defer dm.mutex.Unlock()

	for i, d := range dm.data.Devices {
		if d.ID == deviceID {
			dm.data.Devices[i].LastSeenAt = time.Now()
			dm.save()
			return
		}
	}
}

func (dm *DeviceManager) GetDevice(deviceID string) *Device {
	dm.mutex.RLock()
	defer dm.mutex.RUnlock()

	for _, d := range dm.data.Devices {
		if d.ID == deviceID {
			return &d
		}
	}
	return nil
}

func (dm *DeviceManager) GetAllDevices() []Device {
	dm.mutex.RLock()
	defer dm.mutex.RUnlock()

	return append([]Device{}, dm.data.Devices...)
}

func (dm *DeviceManager) UpdateDeviceStats(deviceID string, filesCount int, totalSizeMB int64) {
	dm.mutex.Lock()
	defer dm.mutex.Unlock()

	for i, d := range dm.data.Devices {
		if d.ID == deviceID {
			dm.data.Devices[i].FilesCount = filesCount
			dm.data.Devices[i].TotalSizeMB = totalSizeMB
			dm.save()
			return
		}
	}
}

func (dm *DeviceManager) DeviceExists(deviceID string) bool {
	dm.mutex.RLock()
	defer dm.mutex.RUnlock()

	for _, d := range dm.data.Devices {
		if d.ID == deviceID {
			return true
		}
	}
	return false
}
