package main

import (
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"log"
	"math/big"
	"net"
	"net/http"
	"os"
	"strings"
	"time"
)

func main() {
	log.SetFlags(log.Ldate | log.Ltime | log.Lmicroseconds)

	apiKey, err := loadOrGenerateAPIKey()
	if err != nil {
		log.Fatalf("Failed to load/generate API key: %v", err)
	}

	storage, err := NewStorage(PhotosDir)
	if err != nil {
		log.Fatalf("Failed to initialize storage: %v", err)
	}

	db, err := NewDatabase(DatabasePath)
	if err != nil {
		log.Fatalf("Failed to initialize database: %v", err)
	}
	defer db.Close()

	// Очищаем записи о файлах, которые были удалены вручную
	if removed, err := db.CleanupMissingFiles(); err != nil {
		log.Printf("Warning: cleanup failed: %v", err)
	} else if removed > 0 {
		log.Printf("Cleaned up %d orphaned database records", removed)
	}

	devices, err := NewDeviceManager(DevicesPath)
	if err != nil {
		log.Fatalf("Failed to initialize device manager: %v", err)
	}

	handlers := NewHandlers(db, storage, devices)
	middleware := NewMiddleware(apiKey)

	mux := http.NewServeMux()

	mux.HandleFunc("/api/health", handlers.Health)
	mux.HandleFunc("/api/auth/verify", handlers.AuthVerify)
	mux.HandleFunc("/api/device/register", handlers.DeviceRegister)
	mux.HandleFunc("/api/devices", handlers.DevicesList)
	mux.HandleFunc("/api/sync/check", handlers.SyncCheck)
	mux.HandleFunc("/api/upload", handlers.Upload)
	mux.HandleFunc("/api/stats", handlers.Stats)
	mux.HandleFunc("/", handlers.NotFound)

	var handler http.Handler = mux
	handler = middleware.Auth(handler)
	handler = middleware.RateLimit(handler)
	handler = middleware.MaxBodySize(handler)
	handler = middleware.Logging(handler)

	fmt.Println("PhotoSync Server v" + Version)
	fmt.Printf("Storage: %s\n", PhotosDir)
	fmt.Printf("Database: %s\n", DatabasePath)
	fmt.Printf("API Key: %s (saved to %s)\n", apiKey, ApiKeyFile)

	// Проверяем/генерируем сертификаты для HTTPS
	httpsEnabled := ensureCertificates()

	if httpsEnabled {
		fmt.Printf("HTTPS server: :%d\n", ServerPortHTTPS)

		// Только HTTPS
		addrHTTPS := fmt.Sprintf(":%d", ServerPortHTTPS)
		if err := http.ListenAndServeTLS(addrHTTPS, CertFile, KeyFile, handler); err != nil {
			log.Fatalf("HTTPS server failed: %v", err)
		}
	} else {
		// Fallback на HTTP если сертификаты не сгенерировались
		fmt.Printf("WARNING: HTTPS disabled, using HTTP on :%d\n", ServerPort)
		addr := fmt.Sprintf(":%d", ServerPort)
		if err := http.ListenAndServe(addr, handler); err != nil {
			log.Fatalf("Server failed: %v", err)
		}
	}
}

func ensureCertificates() bool {
	// Проверяем существуют ли сертификаты
	_, certErr := os.Stat(CertFile)
	_, keyErr := os.Stat(KeyFile)

	if certErr == nil && keyErr == nil {
		log.Printf("Using existing certificates: %s, %s", CertFile, KeyFile)
		return true
	}

	// Генерируем самоподписанный сертификат
	log.Println("Generating self-signed certificate...")

	privateKey, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		log.Printf("Failed to generate private key: %v", err)
		return false
	}

	// Получаем локальные IP адреса
	localIPs := getLocalIPs()

	template := x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject: pkix.Name{
			Organization: []string{"PhotoSync Server"},
			CommonName:   "PhotoSync",
		},
		NotBefore:             time.Now(),
		NotAfter:              time.Now().AddDate(10, 0, 0), // 10 лет
		KeyUsage:              x509.KeyUsageKeyEncipherment | x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		IPAddresses:           localIPs,
		DNSNames:              []string{"localhost", "photosync.local"},
	}

	certDER, err := x509.CreateCertificate(rand.Reader, &template, &template, &privateKey.PublicKey, privateKey)
	if err != nil {
		log.Printf("Failed to create certificate: %v", err)
		return false
	}

	// Сохраняем сертификат
	certFile, err := os.Create(CertFile)
	if err != nil {
		log.Printf("Failed to create cert file: %v", err)
		return false
	}
	pem.Encode(certFile, &pem.Block{Type: "CERTIFICATE", Bytes: certDER})
	certFile.Close()

	// Сохраняем приватный ключ
	keyFile, err := os.Create(KeyFile)
	if err != nil {
		log.Printf("Failed to create key file: %v", err)
		return false
	}
	pem.Encode(keyFile, &pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(privateKey)})
	keyFile.Close()

	log.Printf("Self-signed certificate generated: %s, %s", CertFile, KeyFile)
	log.Printf("Certificate valid for IPs: %v", localIPs)
	return true
}

func getLocalIPs() []net.IP {
	ips := []net.IP{net.ParseIP("127.0.0.1")}

	interfaces, err := net.Interfaces()
	if err != nil {
		return ips
	}

	for _, iface := range interfaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}

		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}

		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}

			if ip != nil && ip.To4() != nil && !ip.IsLoopback() {
				ips = append(ips, ip)
			}
		}
	}

	return ips
}

func loadOrGenerateAPIKey() (string, error) {
	data, err := os.ReadFile(ApiKeyFile)
	if err == nil {
		key := strings.TrimSpace(string(data))
		if len(key) >= 8 {
			log.Printf("Loaded existing API key from %s", ApiKeyFile)
			return key, nil
		}
	}

	// Короткий ключ для удобства тестирования (8 символов)
	key, err := generateAPIKey(8)
	if err != nil {
		return "", fmt.Errorf("failed to generate API key: %w", err)
	}

	if err := os.WriteFile(ApiKeyFile, []byte(key), 0600); err != nil {
		return "", fmt.Errorf("failed to save API key: %w", err)
	}

	log.Printf("Generated new API key and saved to %s", ApiKeyFile)
	return key, nil
}

func generateAPIKey(length int) (string, error) {
	const charset = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

	result := make([]byte, length)
	randomBytes := make([]byte, length)

	if _, err := rand.Read(randomBytes); err != nil {
		return "", err
	}

	for i := 0; i < length; i++ {
		result[i] = charset[int(randomBytes[i])%len(charset)]
	}

	return string(result), nil
}
