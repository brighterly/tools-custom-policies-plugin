# Quick Start Guide

## 🚀 Get Started in a few steps

### Build & Install Plugin
```bash
./gradlew buildPlugin
# Install the .zip from build/distributions/ in PhpStorm
```

## ✨ What You Get

**Before:**
```php
Route::get('/bookings/{booking}', 'show')
    ->can('view', 'booking')  // ❌ No navigation
    ->name('admin.bookings.show');
```

**After:**
```php
Route::get('/bookings/{booking}', 'show')
    ->can('view', 'booking')  // ✅ Ctrl+Click → BookingPolicy::view()
    ->name('admin.bookings.show');
```

## 🎯 Key Benefits

- **100% Dynamic**: Discovers all policies automatically
- **Multi-Namespace**: Works with Tutor, Customer, Admin, etc.
- **Smart Autocomplete**: Knows which abilities belong to which models

## 📝 Workflow

1. **Create a new policy** → `app/Policies/Namespace/YourPolicy.php`
2. **Add to PoliciesMap** → `app/Policies/Namespace/${Namespace}PoliciesMap.php`
3. **Done!** → Ctrl+Click works immediately

## 📚 Full Documentation

See [README.md](./README.md) for complete documentation.
