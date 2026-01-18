package main

import (
	"encoding/json"
	"io"
	"log"
	"mime"
	"net/http"
	"path/filepath"
	"strings"
	"time"
)

type Handlers struct {
	db      *Database
	storage *Storage
	devices *DeviceManager
}

func NewHandlers(db *Database, storage *Storage, devices *DeviceManager) *Handlers {
	return &Handlers{
		db:      db,
		storage: storage,
		devices: devices,
	}
}

type HealthResponse struct {
	Status  string `json:"status"`
	Version string `json:"version"`
}

type AuthVerifyResponse struct {
	Valid bool `json:"valid"`
}

type SyncCheckRequest struct {
	DeviceID        string   `json:"device_id,omitempty"`
	Hashes          []string `json:"hashes"`
	DeleteAfterDays int      `json:"delete_after_days,omitempty"`
}

type SyncCheckResponse struct {
	Missing   []string `json:"missing"`
	Deletable []string `json:"deletable"`
}

type UploadResponse struct {
	Success    bool   `json:"success"`
	ServerPath string `json:"server_path,omitempty"`
	Error      string `json:"error,omitempty"`
}

type StatsResponse struct {
	TotalFiles   int    `json:"total_files"`
	TotalSizeMB  int64  `json:"total_size_mb"`
	PhotoCount   int    `json:"photo_count"`
	VideoCount   int    `json:"video_count"`
	OldestFileAt string `json:"oldest_file_at,omitempty"`
	NewestFileAt string `json:"newest_file_at,omitempty"`
}

type DeviceRegisterRequest struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	Model          string `json:"model"`
	Manufacturer   string `json:"manufacturer"`
	AndroidVersion string `json:"android_version"`
	AppVersion     string `json:"app_version"`
}

type DeviceRegisterResponse struct {
	Success bool   `json:"success"`
	Message string `json:"message,omitempty"`
}

type DevicesListResponse struct {
	Devices []Device `json:"devices"`
}

func (h *Handlers) Health(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, `{"error": "method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	response := HealthResponse{
		Status:  "ok",
		Version: Version,
	}

	sendJSON(w, http.StatusOK, response)
}

func (h *Handlers) AuthVerify(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, `{"error": "method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	response := AuthVerifyResponse{Valid: true}
	sendJSON(w, http.StatusOK, response)
}

func (h *Handlers) DeviceRegister(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, `{"error": "method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	var req DeviceRegisterRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		log.Printf("Error decoding device register request: %v", err)
		http.Error(w, `{"error": "invalid JSON"}`, http.StatusBadRequest)
		return
	}

	if req.ID == "" {
		http.Error(w, `{"error": "missing device ID"}`, http.StatusBadRequest)
		return
	}

	device := &Device{
		ID:             req.ID,
		Name:           req.Name,
		Model:          req.Model,
		Manufacturer:   req.Manufacturer,
		AndroidVersion: req.AndroidVersion,
		AppVersion:     req.AppVersion,
	}

	if err := h.devices.RegisterDevice(device); err != nil {
		log.Printf("Error registering device: %v", err)
		http.Error(w, `{"error": "failed to register device"}`, http.StatusInternalServerError)
		return
	}

	response := DeviceRegisterResponse{
		Success: true,
		Message: "Device registered successfully",
	}
	sendJSON(w, http.StatusOK, response)
}

func (h *Handlers) DevicesList(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, `{"error": "method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	devices := h.devices.GetAllDevices()
	response := DevicesListResponse{Devices: devices}
	sendJSON(w, http.StatusOK, response)
}

func (h *Handlers) SyncCheck(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, `{"error": "method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	var req SyncCheckRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		log.Printf("Error decoding sync check request: %v", err)
		http.Error(w, `{"error": "invalid JSON"}`, http.StatusBadRequest)
		return
	}

	// Обновляем last_seen для устройства
	if req.DeviceID != "" {
		h.devices.UpdateLastSeen(req.DeviceID)
	}

	var missing []string
	var err error

	if req.DeviceID != "" {
		missing, err = h.db.GetMissingHashesForDevice(req.Hashes, req.DeviceID)
	} else {
		missing, err = h.db.GetMissingHashes(req.Hashes)
	}

	if err != nil {
		log.Printf("Error getting missing hashes: %v", err)
		http.Error(w, `{"error": "internal server error"}`, http.StatusInternalServerError)
		return
	}

	// Используем значение от клиента, или дефолтное из конфига
	deleteAfterDays := req.DeleteAfterDays
	if deleteAfterDays <= 0 {
		deleteAfterDays = DaysBeforeDelete
	}

	var deletable []string
	if req.DeviceID != "" {
		deletable, err = h.db.GetDeletableHashesForDevice(req.Hashes, deleteAfterDays, req.DeviceID)
	} else {
		deletable, err = h.db.GetDeletableHashes(req.Hashes, deleteAfterDays)
	}

	if err != nil {
		log.Printf("Error getting deletable hashes: %v", err)
		http.Error(w, `{"error": "internal server error"}`, http.StatusInternalServerError)
		return
	}

	response := SyncCheckResponse{
		Missing:   missing,
		Deletable: deletable,
	}

	if response.Missing == nil {
		response.Missing = []string{}
	}
	if response.Deletable == nil {
		response.Deletable = []string{}
	}

	deviceInfo := ""
	if req.DeviceID != "" {
		deviceInfo = " [device: " + req.DeviceID[:8] + "]"
	}
	log.Printf("Sync check%s: %d hashes received, %d missing, %d deletable",
		deviceInfo, len(req.Hashes), len(missing), len(deletable))

	sendJSON(w, http.StatusOK, response)
}

func (h *Handlers) Upload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, `{"error": "method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	if err := r.ParseMultipartForm(int64(MaxFileSizeMB) * 1024 * 1024); err != nil {
		log.Printf("Error parsing multipart form: %v", err)
		http.Error(w, `{"error": "failed to parse form"}`, http.StatusBadRequest)
		return
	}

	deviceID := r.FormValue("device_id")

	// original_hash - хеш оригинального файла (до сжатия), используется для дедупликации
	originalHash := r.FormValue("original_hash")
	if originalHash == "" {
		// Для обратной совместимости - используем hash если original_hash не передан
		originalHash = r.FormValue("hash")
	}
	if originalHash == "" {
		http.Error(w, `{"error": "missing original_hash"}`, http.StatusBadRequest)
		return
	}

	if len(originalHash) != 64 {
		http.Error(w, `{"error": "invalid hash format"}`, http.StatusBadRequest)
		return
	}

	filename := r.FormValue("filename")
	if filename == "" {
		http.Error(w, `{"error": "missing filename"}`, http.StatusBadRequest)
		return
	}
	filename = sanitizeFilename(filename)

	createdAtStr := r.FormValue("created_at")
	if createdAtStr == "" {
		http.Error(w, `{"error": "missing created_at"}`, http.StatusBadRequest)
		return
	}

	createdAt, err := time.Parse(time.RFC3339, createdAtStr)
	if err != nil {
		log.Printf("Error parsing created_at: %v", err)
		http.Error(w, `{"error": "invalid created_at format"}`, http.StatusBadRequest)
		return
	}

	ext := strings.ToLower(filepath.Ext(filename))
	if !isAllowedExtension(ext) {
		http.Error(w, `{"error": "file type not allowed"}`, http.StatusBadRequest)
		return
	}

	// Проверяем существует ли файл (по original_hash, без учёта устройства - дедупликация)
	exists, err := h.db.FileExistsByHash(originalHash)
	if err != nil {
		log.Printf("Error checking file existence: %v", err)
		http.Error(w, `{"error": "internal server error"}`, http.StatusInternalServerError)
		return
	}

	if exists {
		existingFile, _ := h.db.GetFileByHash(originalHash)
		log.Printf("File already exists (dedup): %s -> %s", filename, existingFile.ServerPath)
		response := UploadResponse{
			Success:    true,
			ServerPath: existingFile.ServerPath,
		}
		sendJSON(w, http.StatusOK, response)
		return
	}

	file, _, err := r.FormFile("file")
	if err != nil {
		log.Printf("Error getting file from form: %v", err)
		http.Error(w, `{"error": "missing file"}`, http.StatusBadRequest)
		return
	}
	defer file.Close()

	// Сохраняем файл БЕЗ проверки хеша (файл может быть сжат)
	// deviceID используется для разделения папок по устройствам
	serverPath, fileSize, err := h.storage.SaveFileNoHashCheck(file, originalHash, filename, createdAt, deviceID)
	if err != nil {
		log.Printf("Error saving file: %v", err)
		if strings.Contains(err.Error(), "hash mismatch") {
			http.Error(w, `{"error": "hash mismatch"}`, http.StatusBadRequest)
			return
		}
		http.Error(w, `{"error": "failed to save file"}`, http.StatusInternalServerError)
		return
	}

	mediaType := getMediaType(filename)

	record := &FileRecord{
		DeviceID:         deviceID,
		FileHash:         originalHash, // Храним original_hash для дедупликации
		OriginalFilename: filename,
		ServerPath:       serverPath,
		FileSize:         fileSize,
		MediaType:        mediaType,
		CreatedAt:        createdAt,
	}

	if err := h.db.InsertFile(record); err != nil {
		log.Printf("Error inserting file record: %v", err)
		http.Error(w, `{"error": "failed to save metadata"}`, http.StatusInternalServerError)
		return
	}

	deviceInfo := ""
	if deviceID != "" && len(deviceID) >= 8 {
		deviceInfo = " [" + deviceID[:8] + "]"
	}
	log.Printf("File uploaded%s: %s -> %s (%d bytes)", deviceInfo, filename, serverPath, fileSize)

	response := UploadResponse{
		Success:    true,
		ServerPath: serverPath,
	}
	sendJSON(w, http.StatusOK, response)
}

func sendJSON(w http.ResponseWriter, status int, data interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(data); err != nil {
		log.Printf("Error encoding JSON response: %v", err)
	}
}

func getMediaType(filename string) string {
	ext := strings.ToLower(filepath.Ext(filename))

	mimeType := mime.TypeByExtension(ext)
	if mimeType == "" {
		switch ext {
		case ".jpg", ".jpeg":
			return "image/jpeg"
		case ".png":
			return "image/png"
		case ".gif":
			return "image/gif"
		case ".webp":
			return "image/webp"
		case ".heic":
			return "image/heic"
		case ".mp4":
			return "video/mp4"
		case ".mov":
			return "video/quicktime"
		case ".avi":
			return "video/x-msvideo"
		case ".mkv":
			return "video/x-matroska"
		case ".3gp":
			return "video/3gpp"
		default:
			return "application/octet-stream"
		}
	}

	return mimeType
}

func (h *Handlers) Stats(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, `{"error": "method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	// Получаем device_id из query параметра
	deviceID := r.URL.Query().Get("device_id")

	var stats *StatsResponse
	var err error

	if deviceID != "" {
		stats, err = h.db.GetStatsForDevice(deviceID)
	} else {
		stats, err = h.db.GetStats()
	}

	if err != nil {
		log.Printf("Error getting stats: %v", err)
		http.Error(w, `{"error": "internal server error"}`, http.StatusInternalServerError)
		return
	}

	sendJSON(w, http.StatusOK, stats)
}

func (h *Handlers) NotFound(w http.ResponseWriter, r *http.Request) {
	http.Error(w, `{"error": "not found"}`, http.StatusNotFound)
}

func drainBody(body io.ReadCloser) {
	io.Copy(io.Discard, body)
	body.Close()
}
